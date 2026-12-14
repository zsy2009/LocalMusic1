from fastapi import HTTPException

MEMBERSHIP_ORDER = "CASE WHEN members.SortPosition IS NULL THEN 1 ELSE 0 END, members.SortPosition, members.AddedAt"


def add_collection_columns(cursor):
    for table in ("Songs", "PlaylistSongs", "Favorites"):
        # Existing rows have no recorded addition time. Leave it unknown.
        cursor.execute(f"""
            IF COL_LENGTH('{table}', 'AddedAt') IS NULL
                ALTER TABLE {table} ADD AddedAt DATETIME2 NULL DEFAULT SYSUTCDATETIME();
        """)
    for table in ("PlaylistSongs", "Favorites"):
        cursor.execute(f"""
            IF COL_LENGTH('{table}', 'SortPosition') IS NULL
                ALTER TABLE {table} ADD SortPosition INT NULL;
        """)


def lock_collection(cursor, user_id, playlist_id=None):
    if playlist_id is None:
        cursor.execute("SELECT UserID FROM Users WITH (UPDLOCK, HOLDLOCK) WHERE UserID = ?", user_id)
        if cursor.fetchone() is None:
            raise HTTPException(404, "账号不存在。")
        return "Favorites", "UserID", user_id

    cursor.execute("SELECT UserID FROM Playlists WITH (UPDLOCK, HOLDLOCK) WHERE PlaylistID = ?", playlist_id)
    owner = cursor.fetchone()
    if owner is None:
        raise HTTPException(404, "歌单不存在。")
    if owner.UserID != user_id:
        raise HTTPException(403, "无权修改此歌单。")
    return "PlaylistSongs", "PlaylistID", playlist_id


def mutate_collection(cursor, user_id, playlist_id, action, requested_ids, previous_ids=None):
    ids = list(dict.fromkeys(requested_ids))
    if action == "order" and len(ids) != len(requested_ids):
        raise HTTPException(400, "自定义顺序中包含重复歌曲。")

    table, owner_column, owner = lock_collection(cursor, user_id, playlist_id)
    if action == "order" and previous_ids is not None:
        cursor.execute(f"""
            SELECT members.SongID FROM {table} members WITH (HOLDLOCK)
            WHERE members.{owner_column} = ?
            ORDER BY {MEMBERSHIP_ORDER}, members.SongID
        """, owner)
        current_ids = [row.SongID for row in cursor.fetchall()]
        if current_ids == ids and current_ids != previous_ids:
            return 0  # A retry after a lost response has already reached the requested state.
        if current_ids != previous_ids:
            raise HTTPException(409, "歌曲列表或顺序已在其他设备更新，请重新载入后调整。")

    cursor.execute("CREATE TABLE #RequestedSongs (SongID INT PRIMARY KEY, Position INT NOT NULL)")
    for start in range(0, len(ids), 500):
        chunk = ids[start:start + 500]
        values = ", ".join(["(?, ?)"] * len(chunk))
        params = [value for position, song_id in enumerate(chunk, start) for value in (song_id, position)]
        cursor.execute(f"INSERT INTO #RequestedSongs (SongID, Position) VALUES {values}", params)

    if action == "order":
        cursor.execute(f"""
            SELECT COUNT(*), COUNT(requested.SongID)
            FROM {table} members
            LEFT JOIN #RequestedSongs requested ON requested.SongID = members.SongID
            WHERE members.{owner_column} = ?
        """, owner)
        total, matched = cursor.fetchone()
        if total != len(ids) or matched != total:
            raise HTTPException(409, "歌曲列表已变更，请刷新后重新调整顺序。")
        cursor.execute(f"""
            UPDATE members SET SortPosition = requested.Position
            FROM {table} members JOIN #RequestedSongs requested ON requested.SongID = members.SongID
            WHERE members.{owner_column} = ?
        """, owner)
    elif action == "remove":
        cursor.execute(f"""
            DELETE members FROM {table} members
            JOIN #RequestedSongs requested ON requested.SongID = members.SongID
            WHERE members.{owner_column} = ?
        """, owner)
    else:
        cursor.execute("""
            SELECT COUNT(*) FROM #RequestedSongs requested
            JOIN Songs song WITH (HOLDLOCK) ON song.SongID = requested.SongID
        """)
        if cursor.fetchone()[0] != len(ids):
            raise HTTPException(404, "部分歌曲已从曲库移除，请刷新后重试。")
        cursor.execute(f"""
            SELECT ISNULL(MAX(SortPosition), -1)
            FROM {table} WHERE {owner_column} = ?
        """, owner)
        last_position = cursor.fetchone()[0]
        # Give legacy or individually liked songs positions before appending the batch.
        cursor.execute(f"""
            WITH unpositioned AS (
                SELECT SortPosition, ROW_NUMBER() OVER (ORDER BY AddedAt, SongID) AS RelativePosition
                FROM {table} WHERE {owner_column} = ? AND SortPosition IS NULL
            )
            UPDATE unpositioned SET SortPosition = ? + RelativePosition
        """, owner, last_position)
        last_position += cursor.rowcount
        cursor.execute(f"""
            INSERT INTO {table} ({owner_column}, SongID, SortPosition)
            SELECT ?, requested.SongID, ? + ROW_NUMBER() OVER (ORDER BY requested.Position)
            FROM #RequestedSongs requested
            WHERE NOT EXISTS (
                SELECT 1 FROM {table} members
                WHERE members.{owner_column} = ? AND members.SongID = requested.SongID
            )
        """, owner, last_position, owner)
    return cursor.rowcount
