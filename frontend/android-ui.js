(() => {
    if (!isAndroidApp) return;

    const element = id => document.getElementById(id);
    const leadingIcon = /^(?:[\u2300-\u23ff\u2600-\u27bf\ufe0f\u200d]|[\ud83c-\ud83e][\udc00-\udfff])+\s*/;
    const copy = {
        library: ['曲库', '曲庫', 'Library', 'ライブラリ', '라이브러리'],
        liked: ['收藏', '收藏', 'Favorites', 'お気に入り', '즐겨찾기'],
        mine: ['我的', '我的', 'You', 'マイページ', '내 정보'],
        songs: ['歌曲', '歌曲', 'Songs', '曲', '곡'],
        folders: ['文件夹', '資料夾', 'Folders', 'フォルダ', '폴더'],
        playlists: ['歌单', '歌單', 'Playlists', 'プレイリスト', '재생목록'],
        songCount: ['{count} 首歌曲', '{count} 首歌曲', '{count} songs', '{count} 曲', '{count}곡'],
        folderCount: ['{count} 个文件夹', '{count} 個資料夾', '{count} folders', '{count} フォルダ', '폴더 {count}개'],
        playlistCount: ['{count} 个歌单', '{count} 個歌單', '{count} playlists', '{count} リスト', '재생목록 {count}개'],
        search: ['搜索歌曲或歌手', '搜尋歌曲或歌手', 'Search songs or artists', '曲やアーティストを検索', '곡 또는 아티스트 검색'],
        locate: ['定位', '定位', 'Locate', '曲へ移動', '곡 찾기'],
        results: ['搜索结果', '搜尋結果', 'Search results', '検索結果', '검색 결과'],
        emptyLibrary: ['曲库中还没有歌曲', '曲庫中還沒有歌曲', 'There are no songs in your library', 'ライブラリに曲がありません', '라이브러리에 곡이 없습니다'],
        nowPlaying: ['正在播放', '正在播放', 'Now playing', '再生中', '지금 재생 중'],
        playbackSettings: ['播放与音质', '播放與音質', 'Playback', '再生と音質', '재생 및 음질'],
        play: ['播放', '播放', 'Play', '再生', '재생'],
        pause: ['暂停', '暫停', 'Pause', '一時停止', '일시정지'],
        more: ['更多选项', '更多選項', 'More options', 'その他のオプション', '추가 옵션'],
        seek: ['播放进度', '播放進度', 'Playback position', '再生位置', '재생 위치'],
        lyrics: ['歌词', '歌詞', 'Lyrics', '歌詞', '가사'],
        followLyrics: ['回到当前歌词', '回到目前歌詞', 'Back to current lyric', '現在の歌詞に戻る', '현재 가사로 돌아가기'],
        visualizer: ['节律条', '節律條', 'Visualizer', 'ビジュアライザー', '시각화'],
        speed: ['播放速度', '播放速度', 'Playback speed', '再生速度', '재생 속도'],
        mute: ['静音', '靜音', 'Mute', 'ミュート', '음소거'],
        unmute: ['取消静音', '取消靜音', 'Unmute', 'ミュートを解除', '음소거 해제'],
        downloadSong: ['下载歌曲', '下載歌曲', 'Download song', '曲をダウンロード', '곡 다운로드'],
        preferences: ['应用偏好', '應用程式偏好', 'App preferences', 'アプリの設定', '앱 환경설정'],
        themeColor: ['主题颜色', '主題色彩', 'Theme color', 'テーマカラー', '테마 색상'],
        themeSystem: ['跟随系统', '跟隨系統', 'Follow system', 'システムに合わせる', '시스템 색상 사용'],
        themeSystemFallback: ['当前使用默认绿', '目前使用預設綠', 'Using default green', '既定のグリーンを使用中', '기본 녹색 사용 중'],
        themeDefault: ['默认绿', '預設綠', 'Default green', '既定のグリーン', '기본 녹색'],
        themePresets: ['预设配色', '預設配色', 'Preset colors', 'プリセットカラー', '기본 팔레트'],
        themeBlue: ['海蓝', '海藍', 'Ocean', 'オーシャン', '오션 블루'],
        themePurple: ['薰衣草', '薰衣草', 'Lavender', 'ラベンダー', '라벤더'],
        themeRose: ['玫瑰', '玫瑰', 'Rose', 'ローズ', '로즈'],
        themeAmber: ['琥珀', '琥珀', 'Amber', 'アンバー', '앰버'],
        themeTeal: ['青碧', '青碧', 'Teal', 'ティール', '청록'],
        themeCustom: ['自定义颜色', '自訂色彩', 'Custom color', 'カスタムカラー', '사용자 지정 색상'],
        motionEffects: ['界面动效', '介面動效', 'Interface effects', '画面のアニメーション', '화면 효과'],
        motionSummary: ['页面切换、按压与播放反馈', '頁面切換、按壓與播放回饋', 'Page transitions, press and playback feedback', '画面切り替え、押下、再生時の効果', '화면 전환, 누르기 및 재생 피드백'],
        motionReduced: ['系统已限制动态效果', '系統已限制動態效果', 'Limited by system motion settings', 'システム設定で動きが制限されています', '시스템에서 동작을 줄이도록 설정됨'],
        connectionSettings: ['服务器连接', '伺服器連線', 'Server connection', 'サーバー接続', '서버 연결'],
        support: ['帮助与反馈', '說明與意見回饋', 'Help and feedback', 'ヘルプとフィードバック', '도움말 및 의견'],
        adminUsers: ['用户与封禁管理', '使用者與封鎖管理', 'Users and bans', 'ユーザーと利用制限', '사용자 및 차단 관리'],
        adminBans: ['封禁', '封鎖', 'Bans', '利用制限', '이용 제한'],
        androidActivation: ['安卓开通', 'Android 開通', 'Android activation', 'Android の有効化', 'Android 활성화'],
        account: ['账号设置', '帳號設定', 'Account settings', 'アカウント設定', '계정 설정'],
        back: ['返回', '返回', 'Back', '戻る', '뒤로'],
        removeLike: ['取消收藏', '取消收藏', 'Remove from favorites', 'お気に入りから削除', '즐겨찾기 삭제'],
        saveFailed: ['保存文件失败', '儲存檔案失敗', 'Could not save the file', 'ファイルを保存できませんでした', '파일을 저장하지 못했습니다'],
        saveBusy: ['请先完成正在保存的文件', '請先完成正在儲存的檔案', 'Finish saving the current file first', '現在のファイルの保存を完了してください', '현재 파일 저장을 먼저 완료하세요'],
    };

    function label(key, params = {}) {
        const localized = copy[key]?.[I18N_LANGS.indexOf(currentLang)] || t(key, params);
        return localized.replace(leadingIcon, '')
            .replace(/\{(\w+)\}/g, (match, name) => params[name] ?? match);
    }

    function icon(name) {
        const span = document.createElement('span');
        span.className = 'mc-icon';
        span.dataset.icon = name;
        span.setAttribute('aria-hidden', 'true');
        return span;
    }

    playerPanel.append(element('android-layout').content.cloneNode(true));
    const native = window.MusicCloudNative;
    const shell = element('android-shell');
    const library = element('mc-library');
    const settings = element('mc-settings');
    const cacheSection = element('cover-cache');
    cacheSection.classList.add('mc-preference-group');
    element('mc-app-settings').parentElement.after(cacheSection);
    const player = element('mc-player');
    const playerContent = element('mc-player-content');
    const songDetails = element('mc-song-details');
    const lyricsTrack = element('mc-lyrics-track');
    const lyricsSlot = element('mc-lyrics-slot');
    const followLyrics = element('mc-follow-lyrics');
    const actions = element('mc-actions');
    const seek = element('mc-seek');
    const mini = element('mc-mini-player');
    const quality = element('sel-quality-mobile');
    const qualityPreference = element('mc-quality-preference');
    const theme = window.musicCloudTheme;
    const themeSetting = element('mc-theme-setting');
    const themeDialog = element('mc-theme-dialog');
    const customColor = element('mc-theme-custom');
    const defaultThemeSwatch = '#2b6547';
    const themePresets = new Map([
        ['#416fca', 'themeBlue'], ['#8866c6', 'themePurple'], ['#bd586e', 'themeRose'],
        ['#be833c', 'themeAmber'], ['#388e88', 'themeTeal'],
    ]);
    const motionToggle = element('mc-motion-toggle');
    const motionKey = 'musiccloud_ui_effects';
    const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)');
    const activeEffects = new Set();
    const transitions = new WeakMap();
    const ripples = new WeakMap();
    let motionRequested = localStorage.getItem(motionKey) === '1';
    let nativeReducedMotion = false;
    const mobileLyrics = element('mobile-lyrics-container');
    const renderedCovers = [...playerPanel.querySelectorAll('.mc-art img')];
    let followingLyrics = true;
    let lyricTouchY = 0;
    let group = 'songs';
    let filter = null;
    let librarySnapshot = null;
    let restoringScroll = null;
    let dialogFocus = null;
    let activeModal = null;
    let modalFocus = null;

    element('mc-library').append(element('center-panel'));
    coverCache.observeList(centerList);
    element('mc-search').insertBefore(searchInput, element('mc-clear-search'));
    searchInput.setAttribute('inputmode', 'search');
    searchInput.setAttribute('enterkeyhint', 'search');
    searchInput.setAttribute('autocomplete', 'off');
    element('mc-language-setting').append(element('lang-select'));
    element('mc-wave').append(visCanvas);
    lyricsSlot.prepend(mobileLyrics);
    lyricsSlot.prepend(element('mobile-translation-toggle'));
    mobileLyrics.removeAttribute('style');
    element('mobile-lyrics-list').removeAttribute('style');
    audioPlayer.controls = false;
    qualityPreference.addEventListener('change', () => setPreferredAudioQuality(qualityPreference.value));

    function syncThemeControls() {
        if (!theme) return;
        const { choice, systemAccent } = theme;
        const modes = { system: 'themeSystem', default: 'themeDefault' };
        const summary = modes[choice] || themePresets.get(choice) || 'themeCustom';
        element('mc-theme-summary').textContent = label(summary);
        const systemDetail = element('mc-theme-system-detail');
        systemDetail.hidden = Boolean(systemAccent);
        systemDetail.textContent = label('themeSystemFallback');
        element('mc-theme-system-swatch').style.setProperty('--swatch', systemAccent || defaultThemeSwatch);
        themeDialog.querySelectorAll('[data-theme-choice]').forEach(button => {
            button.setAttribute('aria-pressed', String(button.dataset.themeChoice === choice));
        });
        const modeColor = choice === 'system' ? systemAccent : defaultThemeSwatch;
        customColor.value = choice.startsWith('#') ? choice : modeColor || defaultThemeSwatch;
        customColor.closest('label').toggleAttribute('data-selected', summary === 'themeCustom');
    }

    function notifyTheme() {
        native?.postMessage(JSON.stringify({ type: 'theme-color', choice: theme.choice }));
    }

    function chooseTheme(choice) {
        if (theme.choice === choice) return;
        theme.choose(choice);
        notifyTheme();
    }

    if (theme) {
        const presets = element('mc-theme-presets');
        for (const [choice, name] of themePresets) {
            const button = document.createElement('button');
            button.type = 'button';
            button.dataset.themeChoice = choice;
            const swatch = document.createElement('span');
            swatch.className = 'mc-theme-swatch';
            swatch.setAttribute('aria-hidden', 'true');
            swatch.style.setProperty('--swatch', choice);
            const text = document.createElement('span');
            text.dataset.text = name;
            button.append(swatch, text);
            presets.append(button);
        }
        document.addEventListener('musiccloud-theme-change', syncThemeControls);
        themeSetting.hidden = false;
        themeSetting.addEventListener('click', () => {
            themeDialog.showModal();
            slideIn(themeDialog, 0, 26);
        });
        themeDialog.addEventListener('click', event => {
            const button = event.target.closest('button[data-theme-choice]');
            if (button) chooseTheme(button.dataset.themeChoice);
        });
        customColor.addEventListener('change', () => chooseTheme(customColor.value));
        notifyTheme();
    }

    function syncMotion({ notifyNative = false } = {}) {
        const reduced = nativeReducedMotion || reducedMotion.matches;
        const enabled = motionRequested && !reduced;
        document.documentElement.classList.toggle('mc-motion-enabled', enabled);
        motionToggle.setAttribute('aria-checked', String(motionRequested));
        const summary = element('mc-motion-summary');
        summary.dataset.text = motionRequested && reduced ? 'motionReduced' : 'motionSummary';
        summary.textContent = label(summary.dataset.text);
        if (!enabled) {
            activeEffects.forEach(effect => effect.cancel());
            lyricEntrance?.cancel();
            cancelLyricScroll();
            updateLyricScroll(false);
        }
        if (notifyNative) native?.postMessage(JSON.stringify({ type: 'ui-effects', enabled: motionRequested }));
    }

    function animateEffect(target, frames, duration) {
        if (!target?.animate || !document.documentElement.classList.contains('mc-motion-enabled')) return null;
        transitions.get(target)?.cancel();
        const effect = target.animate(frames, { duration, easing: 'cubic-bezier(.2, .72, .22, 1)' });
        transitions.set(target, effect);
        activeEffects.add(effect);
        const clear = () => {
            activeEffects.delete(effect);
            if (transitions.get(target) === effect) transitions.delete(target);
        };
        effect.finished.then(clear, clear);
        return effect;
    }

    function slideIn(target, x, y = 0, duration = 240) {
        animateEffect(target, [
            { transform: `translate3d(${x}px, ${y}px, 0)`, opacity: .72 },
            { transform: 'translate3d(0, 0, 0)', opacity: 1 },
        ], duration);
    }

    function pulse(target) {
        animateEffect(target, [{ scale: .88 }, { scale: 1.04, offset: .7 }, { scale: 1 }], 185);
    }

    motionToggle.addEventListener('click', () => {
        motionRequested = !motionRequested;
        localStorage.setItem(motionKey, motionRequested ? '1' : '0');
        syncMotion({ notifyNative: true });
    });
    window.musicCloudAndroidSetReducedMotion = reduced => {
        nativeReducedMotion = reduced === true;
        syncMotion();
    };
    if (reducedMotion.addEventListener) reducedMotion.addEventListener('change', () => syncMotion());
    else reducedMotion.addListener(() => syncMotion());
    syncMotion({ notifyNative: true });

    document.addEventListener('click', event => {
        if (!event.isTrusted || !(event.target instanceof Element) || !document.documentElement.classList.contains('mc-motion-enabled')) return;
        const control = event.target.closest('button, #mobile-lyrics-list li[data-time]');
        if (!control?.animate || control.disabled) return;
        const host = control.classList.contains('song-info') ? control.closest('.song-item') : control;
        const rect = host.getBoundingClientRect();
        if (!rect.width || !rect.height) return;
        const x = event.detail ? Math.max(0, Math.min(rect.width, event.clientX - rect.left)) : rect.width / 2;
        const y = event.detail ? Math.max(0, Math.min(rect.height, event.clientY - rect.top)) : rect.height / 2;
        const radius = Math.hypot(Math.max(x, rect.width - x), Math.max(y, rect.height - y));
        ripples.get(host)?.cancel();
        const layer = document.createElement('span');
        layer.className = 'mc-ripple';
        layer.setAttribute('aria-hidden', 'true');
        const circle = document.createElement('span');
        Object.assign(circle.style, {
            left: `${x - radius}px`, top: `${y - radius}px`, width: `${2 * radius}px`, height: `${2 * radius}px`,
        });
        if (getComputedStyle(host).position === 'static') host.classList.add('mc-ripple-host');
        layer.append(circle);
        host.append(layer);
        const ripple = animateEffect(circle, [
            { transform: 'scale(.08)', opacity: .14 },
            { transform: 'scale(.52)', opacity: .21, offset: .26 },
            { transform: 'scale(1)', opacity: 0 },
        ], 380);
        ripples.set(host, ripple);
        const remove = () => {
            layer.remove();
            if (ripples.get(host) === ripple) ripples.delete(host);
            if (!host.querySelector(':scope > .mc-ripple')) host.classList.remove('mc-ripple-host');
        };
        if (ripple) ripple.finished.then(remove, remove);
        else remove();
    }, true);

    function syncAudioQuality() {
        qualityPreference.replaceChildren(...Object.keys(AUDIO_QUALITY_LABELS).map(value => new Option(t(AUDIO_QUALITY_LABELS[value]), value)));
        qualityPreference.value = preferredAudioQuality();
        const active = element('mc-active-quality');
        active.hidden = !currentSongId || audioQualityLoading;
        active.textContent = active.hidden ? '' : t('qualityCurrentlyPlaying', { quality: audioQualityLabel(activeAudioQuality) });
        const playbackSelect = actions.querySelector('#mc-track-quality');
        if (playbackSelect) populateAudioQualitySelect(playbackSelect);
    }

    function moveToPage(page) {
        shell.dataset.page = page;
        library.hidden = page === 'mine';
        settings.hidden = page !== 'mine';
        document.querySelectorAll('#mc-navigation button').forEach(button => {
            if (button.dataset.page === page) {
                button.setAttribute('aria-current', 'page');
                pulse(button.querySelector('.mc-nav-icon'));
            } else button.removeAttribute('aria-current');
        });
    }

    function openPage(page, focusSongId) {
        if (page === 'mine') getIpInfo();
        const previous = shell.dataset.page;
        if (page === previous) return;
        moveToPage(page);
        if (page === 'favorites') {
            if (currentViewContext.type !== 'favorites') {
                librarySnapshot = { context: currentViewContext, filter, top: centerList.scrollTop };
            }
            navFavorites.click();
        } else if (page === 'library' && currentViewContext.type === 'favorites') {
            const previousLibrary = librarySnapshot;
            if (previousLibrary) {
                restoringScroll = previousLibrary.top;
                if (previousLibrary.filter) {
                    currentViewContext = previousLibrary.context;
                    searchInput.value = previousLibrary.filter.type === 'search' ? previousLibrary.filter.input : '';
                    filterAndRenderList(previousLibrary.filter.type, previousLibrary.filter.keyword, focusSongId);
                } else renderUnfilteredList(previousLibrary.context, focusSongId);
            } else renderDirectory('root', focusSongId);
        }
        const pages = ['library', 'favorites', 'mine'];
        slideIn(page === 'mine' ? settings : library, pages.indexOf(page) > pages.indexOf(previous) ? 22 : -22);
    }

    function syncLibraryHeader() {
        const { type, value } = currentViewContext;
        const favorites = type === 'favorites';
        const root = type === 'folder' && value === 'root';
        const title = filter ? (filter.type === 'search' ? label('results') : filter.keyword)
            : favorites ? label('liked') : root ? label('library') : (value?.Name ?? value);
        element('mc-library-title').textContent = title;
        element('mc-library-back').hidden = favorites || (root && !filter);
        element('mc-locate-current').hidden = favorites;
        element('mc-search').hidden = favorites;
        element('mc-clear-search').hidden = !searchInput.value;
        element('mc-library-filters').hidden = !root || Boolean(filter);
        element('mc-library-filters').querySelectorAll('button').forEach(button => {
            button.setAttribute('aria-pressed', String(button.dataset.group === group));
        });
        if (root && !filter && group === 'folders') {
            element('mc-library-count').textContent = label('folderCount', { count: Object.keys(libraryTree.folders).length });
        } else if (root && !filter && group === 'playlists') {
            element('mc-library-count').textContent = label('playlistCount', { count: myPlaylists.length });
        } else {
            element('mc-library-count').textContent = label('songCount', { count: currentViewPlaylist.length });
        }
    }

    function libraryRendered(activeFilter = null) {
        filter = activeFilter && { ...activeFilter, input: searchInput.value };
        syncLibraryHeader();
        centerList.scrollTop = 0;
        if (restoringScroll !== null && centerList.querySelector('.song-item,.folder-item,.center-empty')) {
            centerList.scrollTop = restoringScroll;
            restoringScroll = null;
        }
        if (!centerList.childElementCount) {
            const empty = document.createElement('p');
            empty.className = 'center-empty';
            empty.textContent = label('emptyLibrary');
            centerList.append(empty);
        }
    }

    function libraryFailed() {
        if (currentViewContext.type === 'favorites') return;
        centerList.replaceChildren();
        const retry = document.createElement('button');
        retry.type = 'button';
        retry.className = 'folder-item';
        retry.dataset.icon = 'sync';
        retry.textContent = `${label('loadFailed')} · ${label('refresh')}`;
        retry.addEventListener('click', loadLibrary);
        centerList.append(retry);
    }

    function handleSearch(keyword) {
        if (keyword) filterAndRenderList('search', keyword);
        else if (filter) renderUnfilteredList(currentViewContext);
        else syncLibraryHeader();
        return true;
    }

    function libraryBack() {
        searchInput.blur();
        if (filter) renderUnfilteredList(currentViewContext);
        else renderDirectory('root');
        slideIn(library, -18);
    }

    function setImage(img, path) {
        img.onerror = () => { img.hidden = true; };
        if (path) {
            img.hidden = false;
            if (img.getAttribute('src') !== path) img.src = path;
        } else {
            img.hidden = true;
            img.removeAttribute('src');
        }
    }

    function artwork(path) {
        const art = icon('music_note');
        art.classList.add('mc-art');
        const img = document.createElement('img');
        img.alt = '';
        img.loading = 'lazy';
        art.append(img);
        coverCache.setImage(img, path);
        return art;
    }

    function decorateSong(row, song) {
        row.prepend(artwork(song.CoverPath));
        const likeMark = icon('favorite');
        likeMark.classList.add('mc-like-mark');
        likeMark.hidden = !myFavorites.has(song.SongID);
        row.append(likeMark);
        const entry = document.createElement('button');
        entry.type = 'button';
        entry.className = 'mc-icon-button mc-song-more';
        entry.dataset.icon = 'more_vert';
        entry.setAttribute('aria-label', `${label('more')} · ${song.Title || label('unknownSong')}`);
        entry.addEventListener('click', () => {
            const isFavorite = myFavorites.has(song.SongID);
            const items = [
                ['favorite', isFavorite ? 'removeLike' : 'like', () => row.querySelector('.favorite-btn').click()],
                ['playlist_add', 'addToPlaylist', () => row.querySelector('.add-to-playlist-btn').click()],
            ];
            if (isCurrentUserAdmin()) items.push(['album', 'customAssets', () => row.querySelector('.custom-asset-btn').click()]);
            openActions(song.Title || label('unknownSong'), items);
        });
        row.append(entry);
    }

    function favoriteChanged(songId, isFavorite) {
        if (songId === currentSongId) syncPlayback();
        const row = centerList.querySelector(`.song-item[data-songid="${songId}"]`);
        const likeMark = row?.querySelector('.mc-like-mark');
        if (likeMark) likeMark.hidden = !isFavorite;
        if (currentViewContext.type === 'favorites') {
            restoringScroll = centerList.scrollTop;
            navFavorites.click();
        }
    }

    function updateCover(songId, path) {
        if (songId === currentSongId) renderedCovers.forEach(img => coverCache.setImage(img, path));
        const rowCover = centerList.querySelector(`.song-item[data-songid="${songId}"] .mc-art img`);
        if (rowCover) coverCache.setImage(rowCover, path);
    }

    function refreshCoverRows(latest) {
        const playing = latest.get(Number(currentSongId));
        if (playing) renderedCovers.forEach(img => coverCache.setImage(img, playing.CoverPath));
        for (const row of centerList.querySelectorAll('.song-item[data-songid]')) {
            const song = latest.get(Number(row.dataset.songid));
            if (song) coverCache.setImage(row.querySelector('.mc-art img'), song.CoverPath);
        }
    }

    function showPlayer(show) {
        if (show && !currentPlayingSong) return;
        const changed = player.hidden === show;
        player.hidden = !show;
        shell.hidden = show;
        if (show) {
            element('mc-playing-heading').focus();
            startVisualizerIfNeeded();
        } else {
            showLyrics(false);
            if (!mini.hidden) element('mc-expand-player').focus({ preventScroll: true });
        }
        if (changed) slideIn(show ? player : shell, 0, show ? 28 : -12);
    }

    function showLyrics(show) {
        if (lyricsSlot.hidden === !show) return;
        if (!show) cancelLyricScroll();
        lyricsSlot.hidden = !show;
        lyricsTrack.hidden = !show;
        (show ? lyricsTrack : playerContent).append(songDetails);
        element('mc-show-lyrics').setAttribute('aria-pressed', String(show));
        player.classList.toggle('mc-lyrics-on', show);
        syncTime();
        if (!player.hidden) slideIn(show ? lyricsSlot : playerContent, 0, show ? 16 : -12);
        if (show) {
            resumeLyricFollow();
            requestAnimationFrame(() => updateLyricScroll(false));
        }
    }

    function resumeLyricFollow() {
        followingLyrics = true;
        followLyrics.hidden = true;
    }

    function pauseLyricFollow() {
        cancelLyricScroll();
        followingLyrics = false;
        followLyrics.hidden = !activeMobileLyricEl;
    }

    function resetLyricScroll() {
        resumeLyricFollow();
    }

    function updateLyricScroll(animate = true) {
        if (player.hidden || lyricsSlot.hidden) return;
        followLyrics.hidden = followingLyrics || !activeMobileLyricEl;
        if (!followingLyrics) return;
        if (!activeMobileLyricEl) return scrollLyricsTo(mobileLyrics, 0, animate);
        const height = mobileLyrics.clientHeight;
        const lineAnchor = Math.min(activeMobileLyricEl.offsetHeight / 2, height * .18);
        const top = Math.max(0, activeMobileLyricEl.offsetTop + lineAnchor - height * .35);
        scrollLyricsTo(mobileLyrics, top, animate);
    }

    function showSongFilter(type, keyword) {
        showPlayer(false);
        openPage('library');
        searchInput.value = '';
        filterAndRenderList(type, keyword);
    }

    function songChanged() {
        const song = currentPlayingSong;
        if (!song) return;
        updateCover(song.SongID, song.CoverPath);
        const title = song.Title || label('unknownSong');
        element('mc-playing-title').textContent = title;
        element('mc-mini-title').textContent = title;
        element('mc-mini-artist').textContent = song.Artists?.join(', ') || label('unknownArtist');
        const tags = element('mc-song-tags');
        tags.replaceChildren();
        const addTag = (type, text) => {
            const tag = document.createElement('button');
            tag.type = 'button';
            tag.dataset.songTag = type;
            tag.textContent = text;
            tag.addEventListener('click', () => showSongFilter(type, text));
            tags.append(tag);
        };
        song.Artists?.forEach(artist => addTag('artist', artist));
        if (song.Album) addTag('album', song.Album);
        mini.hidden = false;
        syncPlayback();
        slideIn(player.hidden ? element('mc-mini-title') : songDetails, 0, 6, 180);
    }

    function durationLabel(seconds) {
        const time = Number.isFinite(seconds) ? Math.max(0, Math.floor(seconds)) : 0;
        const minutes = Math.floor(time / 60);
        const clock = `${minutes % 60}:${String(time % 60).padStart(2, '0')}`;
        return minutes >= 60 ? `${Math.floor(minutes / 60)}:${clock.padStart(5, '0')}` : clock;
    }

    function syncPlayback() {
        const paused = audioPlayer.paused;
        const iconName = paused ? 'play_arrow' : 'pause';
        element('mc-locate-current').disabled = !currentSongId;
        for (const id of ['mc-main-play', 'mc-mini-play']) {
            const button = element(id);
            if (button.dataset.icon !== iconName) {
                button.dataset.icon = iconName;
                pulse(button);
            }
            button.setAttribute('aria-label', label(paused ? 'play' : 'pause'));
        }
        const mode = element('mc-mode');
        mode.dataset.icon = ['repeat', 'repeat_one', 'shuffle'][currentModeIndex];
        mode.setAttribute('aria-label', label(MODES[currentModeIndex].titleKey));
        mode.title = label(MODES[currentModeIndex].titleKey);
        const favorite = element('mc-playing-favorite');
        const liked = myFavorites.has(currentSongId);
        favorite.setAttribute('aria-pressed', String(liked));
        favorite.setAttribute('aria-label', label(liked ? 'removeLike' : 'like'));
    }

    function syncTime() {
        const duration = audioPlayer.duration;
        const ready = Number.isFinite(duration) && duration > 0;
        const elapsed = ready ? audioPlayer.currentTime : 0;
        const progress = ready ? elapsed / duration : 0;
        seek.disabled = !ready;
        seek.value = Math.round(progress * 1000);
        seek.style.setProperty('--progress', `${progress * 100}%`);
        mini.style.setProperty('--progress', `${progress * 100}%`);
        element('mc-elapsed').textContent = durationLabel(elapsed);
        element('mc-duration').textContent = ready && !lyricsSlot.hidden
            ? `−${durationLabel(Math.max(0, duration - elapsed))}` : durationLabel(duration);
        seek.setAttribute('aria-valuetext', `${durationLabel(elapsed)} / ${durationLabel(duration)}`);
    }

    function togglePlayback() {
        if (!currentPlayingSong) return;
        if (audioPlayer.paused) audioPlayer.play().catch(() => showToast(label('loadFailed'), true));
        else audioPlayer.pause();
    }

    function openActions(title, items) {
        dialogFocus = document.activeElement;
        element('mc-action-title').textContent = title;
        const list = element('mc-action-list');
        list.replaceChildren();
        for (const [symbol, key, callback] of items) {
            const isSelect = callback instanceof HTMLSelectElement;
            const row = document.createElement(isSelect ? 'label' : 'button');
            row.className = 'mc-pref-row';
            if (isSelect && callback.id === 'mc-track-quality') row.classList.add('mc-quality-row');
            const text = document.createElement('span');
            text.textContent = label(key);
            row.append(icon(symbol), text);
            if (isSelect) row.append(callback);
            else {
                row.type = 'button';
                row.addEventListener('click', () => {
                    actions.close();
                    callback();
                });
            }
            list.append(row);
        }
        actions.showModal();
        slideIn(actions, 0, 24);
    }

    for (const sheet of [actions, themeDialog]) {
        sheet.addEventListener('click', event => {
            if (event.target !== sheet) return;
            const bounds = sheet.getBoundingClientRect();
            if (event.clientX < bounds.left || event.clientX >= bounds.right ||
                    event.clientY < bounds.top || event.clientY >= bounds.bottom) sheet.close();
        });
    }
    actions.addEventListener('close', () => { if (!activeModal) dialogFocus?.focus(); });
    element('mc-player-more').addEventListener('click', () => {
        const qualityOptions = quality.cloneNode(true);
        qualityOptions.id = 'mc-track-quality';
        qualityOptions.value = quality.value;
        qualityOptions.addEventListener('change', () => setPreferredAudioQuality(qualityOptions.value));
        const speed = document.createElement('select');
        [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2].forEach(rate => speed.add(new Option(`${rate}×`, rate)));
        speed.value = audioPlayer.playbackRate;
        speed.addEventListener('change', () => {
            audioPlayer.defaultPlaybackRate = Number(speed.value);
            audioPlayer.playbackRate = Number(speed.value);
        });
        const items = [
            ['graphic_eq', 'qualityTitle', qualityOptions],
            ['speed', 'speed', speed],
            [audioPlayer.muted ? 'volume_off' : 'volume_up', audioPlayer.muted ? 'unmute' : 'mute', () => { audioPlayer.muted = !audioPlayer.muted; }],
            ['graphic_eq', isVisualizerEnabled ? 'visualizerOnTitle' : 'visualizerOffTitle', () => visualizerToggleBtn.click()],
            ['search', 'locateCurrent', () => {
                showPlayer(false);
                openPage('library', currentSongId);
                element('locate-current-btn').click();
            }],
            ['download', 'downloadSong', downloadCurrentSong],
        ];
        const song = currentPlayingSong;
        if (!lyricsSlot.hidden && song?.Album && song.Artists?.length) {
            items.push(['album', 'album', () => showSongFilter('album', song.Album)]);
        }
        openActions(label('playbackSettings'), items);
    });

    element('mc-navigation').addEventListener('click', event => {
        const button = event.target.closest('button[data-page]');
        if (button) openPage(button.dataset.page);
    });
    element('mc-library-filters').addEventListener('click', event => {
        const button = event.target.closest('button[data-group]');
        if (!button || button.dataset.group === group) return;
        group = button.dataset.group;
        renderDirectory('root');
    });
    element('mc-account').addEventListener('click', () => {
        if (shell.dataset.page === 'mine') profileBtn.click();
        else openPage('mine');
    });
    element('mc-library-back').addEventListener('click', libraryBack);
    centerList.addEventListener('click', event => {
        if (event.target.closest('.folder-item[data-icon="folder"], .playlist-name-span')) slideIn(library, 18);
    });
    element('mc-clear-search').addEventListener('click', () => {
        searchInput.value = '';
        handleSearch('');
    });
    element('mc-expand-player').addEventListener('click', () => showPlayer(true));
    element('mc-collapse-player').addEventListener('click', () => showPlayer(false));
    element('mc-show-lyrics').addEventListener('click', () => showLyrics(lyricsSlot.hidden));
    element('mc-mini-play').addEventListener('click', togglePlayback);
    element('mc-main-play').addEventListener('click', togglePlayback);
    function playLyric(line) {
        resumeLyricFollow();
        seekToLyricFromElement(line);
        if (line === activeMobileLyricEl) updateLyricScroll();
    }

    mobileLyrics.addEventListener('click', event => {
        const line = event.target.closest('li[data-time]');
        if (line) playLyric(line);
    });
    mobileLyrics.addEventListener('keydown', event => {
        if ((event.key === 'Enter' || event.key === ' ') && event.target.matches('li[data-time]')) {
            event.preventDefault();
            playLyric(event.target);
        } else if (['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End'].includes(event.key)) pauseLyricFollow();
    });
    mobileLyrics.addEventListener('wheel', event => { if (event.deltaY) pauseLyricFollow(); }, { passive: true });
    mobileLyrics.addEventListener('touchstart', event => { lyricTouchY = event.touches[0].clientY; }, { passive: true });
    mobileLyrics.addEventListener('touchmove', event => {
        if (event.touches.length === 1 && Math.abs(event.touches[0].clientY - lyricTouchY) > 8) pauseLyricFollow();
    }, { passive: true });
    followLyrics.addEventListener('click', () => {
        resumeLyricFollow();
        updateLyricScroll();
    });
    window.addEventListener('resize', () => updateLyricScroll(false));
    searchInput.addEventListener('keydown', event => { if (event.key === 'Enter') searchInput.blur(); });
    seek.addEventListener('input', () => {
        resumeLyricFollow();
        audioPlayer.currentTime = Number(seek.value) / 1000 * audioPlayer.duration;
    });
    audioPlayer.addEventListener('seeked', syncLyricsToTime);
    for (const type of ['timeupdate', 'loadedmetadata', 'durationchange', 'emptied', 'seeking']) audioPlayer.addEventListener(type, syncTime);
    for (const type of ['play', 'pause', 'ended']) audioPlayer.addEventListener(type, syncPlayback);
    playerPanel.addEventListener('click', event => {
        const action = event.target.closest('button[data-action]');
        if (action) {
            event.stopPropagation();
            element(action.dataset.action).click();
            syncPlayback();
        }
    });

    function syncProfile() {
        element('mc-nickname').textContent = userNickname.textContent;
        const avatar = userAvatar.getAttribute('src');
        settings.querySelectorAll('.mc-avatar img').forEach(img => setImage(img, avatar));
        setImage(element('mc-account').querySelector('img'), avatar);
        element('mc-admin-settings').hidden = !isCurrentUserAdmin();
    }

    function syncPreference() {
        const toggle = settings.querySelector('[role="switch"]');
        toggle.setAttribute('aria-checked', String(isVisualizerEnabled));
        toggle.disabled = visualizerToggleBtn.disabled;
        element('mc-wave').hidden = !isVisualizerEnabled;
    }

    const watchText = (source, update) => new MutationObserver(update).observe(source, { subtree: true, childList: true, characterData: true });
    watchText(userNickname, syncProfile);
    new MutationObserver(syncProfile).observe(userAvatar, { attributes: true, attributeFilter: ['src'] });
    new MutationObserver(syncPreference).observe(visualizerToggleBtn, { attributes: true, attributeFilter: ['aria-pressed', 'disabled'] });
    watchText(element('loc-weather-text'), () => { element('mc-weather').textContent = element('loc-weather-text').textContent; });
    watchText(element('ip-info-box'), () => { element('mc-ip-info').textContent = element('ip-info-box').textContent.trim().replace(/\s+/g, ' '); });
    watchText(element('nav-sync-library'), () => {
        settings.querySelector('[data-action="nav-sync-library"] [data-text]').textContent =
            element('nav-sync-library').textContent.replace(leadingIcon, '');
    });

    document.querySelectorAll('[data-native-settings]').forEach(button => {
        if (isAndroidDirect) return;
        button.hidden = false;
        button.addEventListener('click', () => { window.location.href = '/.musiccloud/settings'; });
    });

    const fullPages = {
        'profile-modal': 'profile-close-btn', 'admin-modal': 'admin-close-btn', 'android-modal': 'android-close',
        'ticket-modal': 'ticket-header-close-btn', 'announcement-modal': 'announcement-header-close-btn',
        'custom-asset-modal': 'custom-asset-close-btn',
    };

    function modalBack(modal) {
        if (modal.dataset.pane && modal.dataset.pane !== 'list') {
            setModalPane(modal, 'list');
            return;
        }
        if (fullPages[modal.id]) element(fullPages[modal.id]).click();
        else modal.querySelector('.modal-card > .btn-secondary:last-child')?.click();
        if (modal.classList.contains('show')) closeModal(modal);
    }

    for (const [id, closeId] of Object.entries(fullPages)) {
        const modal = element(id);
        const card = modal.querySelector('.modal-card');
        const title = card.querySelector('h2');
        title.id ||= `${id}-title`;
        const bar = document.createElement('header');
        bar.className = 'mc-modal-bar';
        const back = document.createElement('button');
        back.type = 'button';
        back.className = 'mc-icon-button';
        back.dataset.icon = 'arrow_back';
        back.dataset.label = 'back';
        back.addEventListener('click', () => modalBack(modal));
        bar.append(back, title);
        card.prepend(bar);
        modal.classList.add('mc-page-modal');
        modal.setAttribute('aria-labelledby', title.id);
        element(closeId).classList.add('mc-original-close');
    }

    const adminTabs = document.createElement('div');
    adminTabs.className = 'mc-segments';
    adminTabs.setAttribute('role', 'group');
    adminTabs.dataset.label = 'adminUsers';
    const adminPanes = [...adminModal.querySelectorAll('.admin-section')];
    adminModal.querySelector('.mc-modal-bar').after(adminTabs);
    [
        ['userListTitle', 'person'], ['adminBans', 'manage_accounts'], ['createUser', 'add'],
    ].forEach(([key, symbol], index) => {
        const tab = document.createElement('button');
        tab.type = 'button';
        tab.dataset.text = key;
        tab.dataset.label = key;
        tab.dataset.icon = symbol;
        const pane = adminPanes[[1, 2, 0][index]];
        tab.setAttribute('aria-pressed', String(index === 0));
        pane.hidden = index !== 0;
        tab.addEventListener('click', () => {
            if (!pane.hidden) return;
            adminPanes.forEach(item => { item.hidden = item !== pane; });
            [...adminTabs.children].forEach(item => item.setAttribute('aria-pressed', String(item === tab)));
            adminModal.querySelector('.modal-card').scrollTop = 0;
            slideIn(pane, 12);
        });
        adminTabs.append(tab);
    });
    element('admin-android-btn').classList.add('mc-original-close');

    function setupMessages(prefix, createLabel) {
        const modal = element(`${prefix}-modal`);
        const create = element(`${prefix}-create-section`);
        const refresh = element(`${prefix}-refresh-btn`);
        const bar = modal.querySelector('.mc-modal-bar');
        const add = document.createElement('button');
        add.type = 'button';
        add.className = 'mc-icon-button mc-compose-message';
        add.dataset.icon = 'add';
        add.dataset.label = createLabel;
        add.addEventListener('click', () => setModalPane(modal, 'create'));
        refresh.classList.add('mc-icon-button', 'mc-message-refresh');
        refresh.dataset.icon = 'sync';
        bar.append(refresh, add);
        modal.addEventListener('click', event => {
            if (event.target.closest(`.${prefix}-list-item`)) setModalPane(modal, 'detail');
        });
        new MutationObserver(() => { add.hidden = create.style.display === 'none' || create.hidden; })
            .observe(create, { attributes: true, attributeFilter: ['style', 'hidden'] });
    }

    function setModalPane(modal, pane) {
        const previous = modal.dataset.pane;
        modal.dataset.pane = pane;
        modal.querySelector('.modal-card').scrollTop = 0;
        if (previous && previous !== pane) slideIn(modal.querySelector('.ticket-grid, .announcement-grid'), pane === 'list' ? -18 : 18);
    }

    setupMessages('ticket', 'ticketCreateTitle');
    setupMessages('announcement', 'announcementCreateTitle');

    const modals = [...document.querySelectorAll('.modal')];
    const modalObserver = new MutationObserver(() => {
        const visible = modals.filter(modal => modal.classList.contains('show')).pop() || null;
        if (visible === activeModal) return;
        const old = activeModal;
        activeModal = visible;
        if (old) delete old.dataset.pane;
        if (visible) {
            if (!old) modalFocus = document.activeElement;
            if (visible.matches('#ticket-modal, #announcement-modal') && !visible.dataset.pane) setModalPane(visible, 'list');
            const card = visible.querySelector('.modal-card');
            card.focus({ preventScroll: true });
            if (visible.classList.contains('mc-page-modal')) slideIn(card, 22);
            else slideIn(card, 0, 24);
        }
        playerPanel.inert = Boolean(visible);
        if (!visible && modalFocus instanceof HTMLElement) modalFocus.focus({ preventScroll: true });
    });
    for (const modal of modals) {
        modal.setAttribute('role', 'dialog');
        modal.setAttribute('aria-modal', 'true');
        modal.querySelector('.modal-card').tabIndex = -1;
        modalObserver.observe(modal, { attributes: true, attributeFilter: ['class'] });
    }

    function back() {
        if (themeDialog.open) themeDialog.close();
        else if (actions.open) actions.close();
        else if (activeModal) modalBack(activeModal);
        else if (!player.hidden) {
            if (!lyricsSlot.hidden) showLyrics(false);
            else showPlayer(false);
        } else if (playerPanel.hidden) return false;
        else if (shell.dataset.page !== 'library') openPage('library');
        else if (filter || currentViewContext.type !== 'folder' || currentViewContext.value !== 'root') libraryBack();
        else return false;
        return true;
    }

    document.addEventListener('keydown', event => {
        if (event.key === 'Escape' && !actions.open && !themeDialog.open && back()) event.preventDefault();
    }, true);

    function translate() {
        document.querySelectorAll('[data-text]').forEach(item => { item.textContent = label(item.dataset.text); });
        document.querySelectorAll('[data-label]').forEach(item => { item.setAttribute('aria-label', label(item.dataset.label)); });
        searchInput.placeholder = label('search');
        searchInput.setAttribute('aria-label', label('search'));
        syncLibraryHeader();
        syncThemeControls();
        syncPlayback();
    }

    let saveReply = null;
    if (native) native.onmessage = event => saveReply?.(event.data);

    function sendFileMessage(type, fields = {}) {
        return new Promise(resolve => {
            saveReply = resolve;
            native.postMessage(JSON.stringify({ type, ...fields }));
        });
    }

    async function saveFile(blob, name) {
        if (!native) return false;
        if (saveReply) {
            showToast(label('saveBusy'), true);
            return true;
        }
        let started = false;
        try {
            const result = await sendFileMessage('save', { name, mime: blob.type, length: blob.size });
            if (result === 'cancel') return true;
            if (result !== 'ready') throw new Error('File could not be opened');
            started = true;
            const chunkSize = 96 * 1024;
            for (let offset = 0; offset < blob.size; offset += chunkSize) {
                const bytes = new Uint8Array(await blob.slice(offset, offset + chunkSize).arrayBuffer());
                let data = '';
                for (const byte of bytes) data += String.fromCharCode(byte);
                if (await sendFileMessage('chunk', { data: btoa(data) }) !== 'ready') throw new Error('File write failed');
            }
            const saved = await sendFileMessage('finish');
            if (saved !== 'saved' && saved !== 'cancel') throw new Error('File save failed');
        } catch (error) {
            if (started) native.postMessage(JSON.stringify({ type: 'abort' }));
            showToast(label('saveFailed'), true);
        } finally {
            saveReply = null;
        }
        return true;
    }

    async function downloadCurrentSong() {
        if (!audioPlayer.getAttribute('src') || !currentPlayingSong) return;
        const title = currentPlayingSong.Title || label('unknownSong');
        try {
            const response = await fetch(audioPlayer.src);
            if (!response.ok) throw new Error('Song unavailable');
            const blob = await response.blob();
            const extensions = { mpeg: 'mp3', mp4: 'm4a', 'x-m4a': 'm4a', 'x-wav': 'wav', 'x-flac': 'flac' };
            const type = blob.type.split(';')[0].split('/')[1];
            const extension = extensions[type] || (/^(aac|aiff|flac|ogg|opus|wav|wma)$/.test(type) ? type : 'audio');
            const name = `${title}.${extension}`;
            if (await saveFile(blob, name)) return;
            const link = document.createElement('a');
            link.href = URL.createObjectURL(blob);
            link.download = name;
            link.click();
            setTimeout(() => URL.revokeObjectURL(link.href), 10_000);
        } catch (error) {
            showToast(label('saveFailed'), true);
        }
    }

    if (native) document.addEventListener('click', async event => {
        const link = event.target.closest('a[download][href^="blob:"]');
        if (!link) return;
        event.preventDefault();
        try {
            await saveFile(await (await fetch(link.href)).blob(), link.download);
        } catch (error) {
            showToast(label('saveFailed'), true);
        }
    });

    window.musicCloudAndroidBack = back;
    window.musicCloudAndroidRefreshIp = () => {
        if (!settings.hidden) getIpInfo();
    };
    window.addEventListener('online', window.musicCloudAndroidRefreshIp);
    window.musicCloudAndroidUI = {
        translate, libraryRendered, libraryFailed, handleSearch, favoriteChanged, decorateSong, updateCover, refreshCoverRows,
        songChanged, syncPlayback, syncAudioQuality, resetLyricScroll, updateLyricScroll, setModalPane, saveFile,
        libraryGroup: () => group,
        prepareSongHome(song) {
            moveToPage('library');
            group = song.Folder ? 'folders' : 'songs';
        },
        prepareCollection(source) {
            if (source.type === 'playlist') group = 'playlists';
            moveToPage(source.type === 'favorites' ? 'favorites' : 'library');
        },
        restoreLibraryAfterRefresh() {
            if (currentViewContext.type === 'favorites') navFavorites.click();
            else if (filter) filterAndRenderList(filter.type, filter.keyword);
            else renderUnfilteredList(currentViewContext);
            return true;
        },
        rerenderFilter() {
            if (!filter) return false;
            filterAndRenderList(filter.type, filter.keyword);
            return true;
        },
    };
    translate();
    syncProfile();
    syncPreference();
})();
