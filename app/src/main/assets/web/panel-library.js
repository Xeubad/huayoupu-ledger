/* 面板库：集中管理整套 UI 样式预设与实时切换，后续样式美化均在此扩展。 */
const PanelLibrary = (() => {
  const STORAGE_KEY = 'shizhang.ui.theme';
  const DEFAULT_ID = 'shizhang';

  const themes = [
    {
      id: 'shizhang',
      name: '暖纸拾账',
      tag: '当前样式',
      description: '暖宣纸底色配深咖字与焦糖描边，手账纸感柔和耐看，随系统切换深浅模式。',
      mode: 'auto',
      chrome: { light: '#fbf7f0', dark: '#231b17' },
      fabRound: false,
      swatches: ['#fbf7f0', '#fffdf9', '#c87842', '#60371e'],
      preview: {
        page: '#fbf7f0',
        surface: '#fffdf9',
        hero: '#f5ecdf',
        soft: '#f5ecdf',
        line: '#dfceba',
        ink: '#3c3028',
        muted: '#705b4d',
        accent: '#853f18',
        fab: '#3c3028',
        fabBorder: '#c87842',
      },
    },
    {
      id: 'native',
      name: '清荷薄荷',
      tag: '原生样式',
      description: '还原旧版花有谱原生视觉：柔雾淡蓝灰底、翡翠薄荷渐变、圆形悬浮记账键。',
      mode: 'light',
      chrome: { light: '#f4f6fa', dark: '#f4f6fa' },
      fabRound: true,
      swatches: ['#f3f6fb', '#e3f3ef', '#48baa3', '#16866c'],
      preview: {
        page: 'linear-gradient(125deg,#f8fafd,#f1f4fa)',
        surface: '#ffffff',
        hero: 'linear-gradient(115deg,#dcf1ea,#e6f6f1)',
        soft: '#e8f5f0',
        line: '#e1e8f0',
        ink: '#101421',
        muted: '#7a879d',
        accent: '#16866c',
        fab: 'linear-gradient(135deg,#48baa3,#16866c)',
        fabBorder: '#48baa3',
      },
    },
    {
      id: 'cobalt',
      name: '晴蓝精算',
      tag: '原创设计',
      description: '冷白底配锐利纯白卡片与深钴蓝强调，层级利落，专业金融精算气质。',
      mode: 'auto',
      chrome: { light: '#f1f5fb', dark: '#0f1726' },
      fabRound: false,
      swatches: ['#f1f5fb', '#ffffff', '#3b82f6', '#1d4ed8'],
      preview: {
        page: '#f1f5fb',
        surface: '#ffffff',
        hero: 'linear-gradient(135deg,#e6effc,#ffffff)',
        soft: '#e9f0fb',
        line: '#d6e1f0',
        ink: '#122038',
        muted: '#5a6d8a',
        accent: '#1d4ed8',
        fab: 'linear-gradient(135deg,#2563eb,#1d4ed8)',
        fabBorder: '#93c5fd',
      },
    },
    {
      id: 'pine',
      name: '松烟手账',
      tag: '原创设计',
      description: '低饱和玉石米白搭配沉静黛青绿与暖赭细节，清雅克制，久看护眼。',
      mode: 'auto',
      chrome: { light: '#f4f6f1', dark: '#131b17' },
      fabRound: false,
      swatches: ['#f4f6f1', '#fcfdf9', '#b87c45', '#1f5c4e'],
      preview: {
        page: '#f4f6f1',
        surface: '#fcfdf9',
        hero: 'linear-gradient(125deg,#e9efe7,#fcfdf9)',
        soft: '#e9efe7',
        line: '#d3dfd1',
        ink: '#1e2d26',
        muted: '#5c6e65',
        accent: '#1f5c4e',
        fab: '#235347',
        fabBorder: '#b87c45',
      },
    },
    {
      id: 'obsidian',
      name: '曜石暗夜',
      tag: '独立暗色',
      description: '常驻深邃炭黑石墨底色与暖琥珀金强调，高对比不刺眼，夜间记账极度舒适。',
      mode: 'dark',
      chrome: { light: '#111318', dark: '#111318' },
      fabRound: false,
      swatches: ['#111318', '#1a1d24', '#323847', '#e5a95c'],
      preview: {
        page: '#111318',
        surface: '#1a1d24',
        hero: 'linear-gradient(145deg,#242834,#181b22)',
        soft: '#252934',
        line: '#323847',
        ink: '#f3f1ec',
        muted: '#98a0b2',
        accent: '#e5a95c',
        fab: 'linear-gradient(135deg,#eec07a,#d8943f)',
        fabBorder: '#f7d9a8',
      },
    },
  ];

  const darkMedia = typeof window !== 'undefined' && window.matchMedia
    ? window.matchMedia('(prefers-color-scheme: dark)')
    : null;

  function findTheme(id) {
    return themes.find((item) => item.id === id) || themes[0];
  }

  function readStored() {
    try {
      const value = window.localStorage.getItem(STORAGE_KEY);
      if (value && themes.some((item) => item.id === value)) return value;
    } catch (_) {
      // 某些受限环境不可用 localStorage 时回退默认值。
    }
    return DEFAULT_ID;
  }

  let activeId = readStored();

  function isDarkNow(theme) {
    if (theme.mode === 'dark') return true;
    if (theme.mode === 'light') return false;
    return Boolean(darkMedia && darkMedia.matches);
  }

  function syncNativeChrome(theme) {
    const dark = isDarkNow(theme);
    const bgHex = dark ? theme.chrome.dark : theme.chrome.light;
    try {
      if (window.LedgerNative && typeof window.LedgerNative.setPanelThemeChrome === 'function') {
        window.LedgerNative.setPanelThemeChrome(theme.id, bgHex, dark);
      }
    } catch (_) {
      // 旧桥或纯浏览器预览时静默跳过。
    }
  }

  function updateEntryState() {
    const theme = findTheme(activeId);
    const state = document.getElementById('panel-library-entry-state');
    if (state) state.textContent = theme.name;
    const badge = document.getElementById('panel-library-active-name');
    if (badge) badge.textContent = theme.name;
  }

  function apply(id, { persist = true, announce = false } = {}) {
    const theme = findTheme(id);
    activeId = theme.id;
    document.documentElement.dataset.uiTheme = theme.id;
    if (persist) {
      try {
        window.localStorage.setItem(STORAGE_KEY, theme.id);
      } catch (_) {}
    }
    updateEntryState();
    syncNativeChrome(theme);
    render();
    if (announce && typeof notify === 'function') {
      notify(`已切换为「${theme.name}」`);
    }
    return theme;
  }

  function previewStyle(pv) {
    return [
      `--pv-page:${pv.page}`,
      `--pv-surface:${pv.surface}`,
      `--pv-hero:${pv.hero}`,
      `--pv-soft:${pv.soft}`,
      `--pv-line:${pv.line}`,
      `--pv-ink:${pv.ink}`,
      `--pv-muted:${pv.muted}`,
      `--pv-accent:${pv.accent}`,
      `--pv-fab:${pv.fab}`,
      `--pv-fab-border:${pv.fabBorder}`,
    ].join(';');
  }

  function render() {
    const list = document.getElementById('panel-theme-list');
    if (!list) return;
    updateEntryState();
    list.innerHTML = themes.map((theme) => {
      const active = theme.id === activeId;
      const swatches = theme.swatches.map((color) => `<i style="background:${color}" aria-hidden="true"></i>`).join('');
      return `
        <button type="button" class="panel-theme-card${active ? ' is-active' : ''}" data-panel-theme="${theme.id}" aria-pressed="${active}">
          <div class="panel-preview" style="${previewStyle(theme.preview)}" aria-hidden="true">
            <div class="panel-preview-head"><span class="panel-preview-title"></span><span class="panel-preview-dot"></span></div>
            <div class="panel-preview-hero">
              <div class="panel-preview-num"><i></i><b></b></div>
              <div class="panel-preview-bars"><span></span><span></span><span></span></div>
            </div>
            <div class="panel-preview-list">
              <div class="panel-preview-row"><i></i><span></span><em></em></div>
              <div class="panel-preview-row"><i></i><span></span><em></em></div>
            </div>
            <div class="panel-preview-nav">
              <span></span><span></span><span class="pv-fab${theme.fabRound ? ' is-round' : ''}"></span><span></span><span></span>
            </div>
          </div>
          <div class="panel-theme-meta">
            <div class="panel-theme-top">
              <span class="panel-theme-name">${theme.name}</span>
              <span class="panel-theme-tag">${theme.tag}</span>
            </div>
            <p class="panel-theme-desc">${theme.description}</p>
            <div class="panel-theme-foot">
              <div class="panel-swatches" aria-hidden="true">${swatches}</div>
              <span class="panel-theme-state">${active ? '<i class="fa-solid fa-circle-check" aria-hidden="true"></i> 当前使用' : '点击应用'}</span>
            </div>
          </div>
        </button>`;
    }).join('');
    list.querySelectorAll('[data-panel-theme]').forEach((button) => {
      button.onclick = () => {
        const nextId = button.dataset.panelTheme;
        if (nextId === activeId) return;
        apply(nextId, { persist: true, announce: true });
      };
    });
  }

  function open() {
    render();
    if (typeof openSettingsPanel === 'function') {
      openSettingsPanel('panel-library', '面板库', '切换整套界面风格，后续样式美化都在这里管理');
    } else if (typeof go === 'function') {
      go('panel-library');
    }
  }

  function init() {
    apply(activeId, { persist: false, announce: false });
    if (darkMedia && typeof darkMedia.addEventListener === 'function') {
      darkMedia.addEventListener('change', () => syncNativeChrome(findTheme(activeId)));
    }
    const entry = document.getElementById('panel-library-entry');
    if (entry) entry.onclick = open;
    const back = document.getElementById('panel-library-back');
    if (back) back.onclick = () => { if (typeof go === 'function') go('settings'); };
  }

  return {
    themes,
    current: () => findTheme(activeId),
    apply,
    render,
    open,
    init,
  };
})();
