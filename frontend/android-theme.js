(() => {
    const root = document.documentElement;
    if (!root.classList.contains('android-app')) return;

    const themeKey = 'musiccloud_theme_color';
    const systemKey = 'musiccloud_system_accent';
    const darkMode = window.matchMedia('(prefers-color-scheme: dark)');
    const colors = {
        light: {
            surface: ['#fafafa', .065],
            'container-low': ['#f4f4f6', .075],
            container: ['#eeeef0', .105],
            'container-high': ['#e8e8eb', .145],
            'on-surface': ['#141519', .065],
            'on-variant': ['#383b42', .10],
            outline: ['#626671', .105],
            'outline-variant': ['#c1c3c9', .115],
            primary: ['#050710', .40],
            'on-primary': ['#ffffff', 0],
            'primary-container': ['#fafafa', .26],
            'on-primary-container': ['#17191f', .14],
            'secondary-container': ['#eef1f4', .14],
            'on-secondary-container': ['#1c2028', .105],
            'inverse-surface': ['#292b30', .14],
            'on-inverse': ['#f6f6f9', .055],
        },
        dark: {
            surface: ['#101115', .055],
            'container-low': ['#17181c', .075],
            container: ['#1b1d22', .11],
            'container-high': ['#24262a', .14],
            'on-surface': ['#f1f2f5', .07],
            'on-variant': ['#d5d8de', .115],
            outline: ['#a5aab3', .13],
            'outline-variant': ['#51555e', .16],
            primary: ['#f0f2f6', .31],
            'on-primary': ['#141519', 0],
            'primary-container': ['#222328', .225],
            'on-primary-container': ['#eceef0', .11],
            'secondary-container': ['#272a30', .15],
            'on-secondary-container': ['#e9ebef', .095],
            'inverse-surface': ['#e5e7ec', .085],
            'on-inverse': ['#202228', .075],
        },
    };

    function hexColor(value) {
        return typeof value === 'string' && value.length === 7 && /^#[0-9a-f]{6}$/i.test(value) ? value.toLowerCase() : '';
    }

    function selection(value) {
        return value === 'default' ? value : hexColor(value) || 'system';
    }

    function tint(base, accent, amount) {
        const channels = [1, 3, 5].map(index => {
            const neutral = parseInt(base.slice(index, index + 2), 16);
            const color = parseInt(accent.slice(index, index + 2), 16);
            return Math.round(neutral + (color - neutral) * amount).toString(16).padStart(2, '0');
        });
        return '#' + channels.join('');
    }

    let choice = selection(localStorage.getItem(themeKey));
    let systemAccent = hexColor(localStorage.getItem(systemKey));

    function apply() {
        const accent = choice === 'system' ? systemAccent : hexColor(choice);
        const roles = darkMode.matches ? colors.dark : colors.light;
        for (const [role, [base, amount]] of Object.entries(roles)) {
            if (accent) root.style.setProperty(`--${role}`, tint(base, accent, amount));
            else root.style.removeProperty(`--${role}`);
        }
        if (accent) root.style.setProperty('--state-layer', root.style.getPropertyValue('--primary') + (darkMode.matches ? '29' : '1f'));
        else root.style.removeProperty('--state-layer');
        document.dispatchEvent(new Event('musiccloud-theme-change'));
    }

    window.musicCloudTheme = {
        get choice() { return choice; },
        get systemAccent() { return systemAccent; },
        choose(value) {
            choice = selection(value);
            localStorage.setItem(themeKey, choice);
            apply();
        },
    };
    window.musicCloudAndroidSetSystemAccent = value => {
        const next = hexColor(value);
        if (next === systemAccent) return;
        systemAccent = next;
        if (next) localStorage.setItem(systemKey, next);
        else localStorage.removeItem(systemKey);
        apply();
    };
    if (darkMode.addEventListener) darkMode.addEventListener('change', apply);
    else darkMode.addListener(apply);
    apply();
})();
