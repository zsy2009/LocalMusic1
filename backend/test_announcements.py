"""Exercise announcement audience and receipt queries without the application database."""
import asyncio
import os
import secrets
import sqlite3
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch


def setUpModule():
    global main
    enter = unittest.enterModuleContext
    state = Path(enter(tempfile.TemporaryDirectory()))
    (state / "relay-token").write_bytes(secrets.token_hex(32).encode())
    enter(patch.dict(os.environ, JWT_SECRET_KEY=secrets.token_hex(32), AMAP_KEY="test",
                     WEATHER_API_KEY="test", MUSICCLOUD_DISABLE_SCHEDULER="1",
                     MUSICCLOUD_ANDROID_STATE=str(state)))
    enter(patch("dotenv.load_dotenv", return_value=False))
    enter(patch("pyodbc.connect", side_effect=AssertionError("SQL Server disabled in tests")))
    enter(patch("database.get_db_connection"))
    import main


class Cursor(sqlite3.Cursor):
    def execute(self, sql, args=()):
        if "OUTPUT INSERTED.AnnouncementID" in sql:
            sql = sql.replace("OUTPUT INSERTED.AnnouncementID", "").replace("SYSUTCDATETIME()", "CURRENT_TIMESTAMP")
            sql += " RETURNING AnnouncementID"
            self.row_factory = None
        else:
            self.row_factory = self.connection.row_factory
        return super().execute(sql.replace("WITH (UPDLOCK, HOLDLOCK)", ""), args)


class AnnouncementTests(unittest.TestCase):
    def setUp(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.row_factory = lambda c, row: SimpleNamespace(**dict(zip((x[0] for x in c.description), row)))
        db.executescript("""
            CREATE TABLE Users(UserID, Username, Nickname);
            CREATE TABLE AnnouncementReads(UserID, AnnouncementID, PRIMARY KEY(UserID, AnnouncementID));
            CREATE TABLE Announcements(AnnouncementID INTEGER PRIMARY KEY, SenderUserID, TargetUserID, TargetRole,
                ShowOnStartup, Title, Body, BodyFormat, IsPinned, IsDeleted, CreatedAt, UpdatedAt);
            INSERT INTO Announcements(AnnouncementID, TargetRole, TargetUserID, ShowOnStartup, IsPinned, IsDeleted)
            VALUES (1,NULL,NULL,1,0,0), (2,'Admin',NULL,1,0,0), (3,'User',NULL,1,1,0),
                   (4,NULL,10,1,0,0), (5,NULL,NULL,0,0,0), (6,NULL,NULL,1,0,1);
        """)
        self.enterContext(patch.object(main, "get_db_connection", return_value=SimpleNamespace(
            cursor=lambda: db.cursor(Cursor), commit=db.commit, rollback=db.rollback, close=lambda: None)))
        self.admin = dict(Role="Admin", UserID=1)
        self.user = dict(Role="User", UserID=10)

    def ids(self, user, pending=True):
        return [a["announcement_id"] for a in main.list_announcements(user, pending)]

    def test_admin_management_does_not_expand_reminders(self):
        self.assertEqual([2, 1], self.ids(self.admin))
        self.assertEqual([3, 5, 4, 2, 1], self.ids(self.admin, False))
        self.assertEqual([3, 4, 1], self.ids(self.user))
        self.assertEqual([3, 5, 4, 1], self.ids(self.user, False))
        with self.assertRaises(main.HTTPException) as caught:
            main.read_announcement(2, self.user)
        self.assertEqual(403, caught.exception.status_code)

    def test_read_is_per_account_and_idempotent(self):
        main.read_announcement(1, self.user)
        main.read_announcement(1, self.user)
        self.assertEqual([3, 4], self.ids(self.user))
        self.assertEqual([3, 1], self.ids(dict(Role="User", UserID=11)))
        self.assertEqual([2, 1], self.ids(self.admin))
        self.assertIn(1, self.ids(self.user, False))

    def test_publish_to_role_and_reject_conflicting_target(self):
        values = dict(title="Notice", body="Test", body_format="markdown", target_user_id="",
                      target_role="Admin", show_on_startup="true", is_pinned="false",
                      attachments=None, user=self.admin)
        with patch.object(main, "list_announcement_attachments", return_value=[]):
            result = asyncio.run(main.create_announcement(**values))
        self.assertEqual("Admin", result["target_role"])
        self.assertTrue(result["show_on_startup"])
        self.assertIn(result["announcement_id"], self.ids(self.admin))
        self.assertNotIn(result["announcement_id"], self.ids(self.user))
        values["target_user_id"] = "10"
        with self.assertRaises(main.HTTPException) as caught:
            asyncio.run(main.create_announcement(**values))
        self.assertEqual(400, caught.exception.status_code)

    def test_private_client_does_not_receive_server_ip(self):
        request = SimpleNamespace(headers={}, client=SimpleNamespace(host="127.0.0.1"))
        with patch.object(main, "_uapi_json") as provider:
            self.assertFalse(main.get_ip_info(request, observed_only=True)["observed"])
            provider.assert_not_called()
