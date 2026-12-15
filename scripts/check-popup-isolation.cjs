'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const main = path.resolve(__dirname, '../app/src/main');
const kotlin = file => fs.readFileSync(path.join(main, 'java/net/ankio/ledger', file), 'utf8');
const web = fs.readFileSync(path.join(process.env.LEDGER_WEB_ROOT || path.join(main, 'assets/web'), 'app.js'), 'utf8');
const bridge = kotlin('ui/LedgerWebBridge.kt');
const activity = kotlin('ui/MainActivity.kt');

// 只约束这两个入口的转发。共享 Activity/桥的其他功能本来就会访问真实业务。
function section(source, start, end) {
  const offset = source.indexOf(start);
  assert.notEqual(offset, -1, `找不到 ${start}`);
  const limit = source.indexOf(end, offset + start.length);
  assert.notEqual(limit, -1, `缺少 ${start} 的结束标记`);
  return source.slice(offset, limit + end.length);
}

for (const [entry, method] of [['editor', 'openPopupEditor'], ['debug', 'previewSavedPopup']]) {
  const handler = section(web, `$('popup-${entry}-entry').onclick=()=>{`, '\n};');
  const body = handler.slice(handler.indexOf('{') + 1, -2).replace(/\s/g, '');
  assert.match(body, new RegExp(`^if\\(native\\?\\.${method}\\)native\\.${method}\\(\\);elsenotify\\('[^']*'\\);$`), entry);
  assert.ok(bridge.includes(`@JavascriptInterface\n    fun ${method}() = onMain { activity.${method}() }\n`), method);
}

// 检测直接依赖，包括绕过试播 Context 的应用单例和业务仓库。
const forbidden = [
  ['权限', /\b(?:\w*Permission\w*|Settings|showSetup|startActivity\w*|canDrawOverlays|addWindow|WindowManager)\b/i],
  ['支付或识别', /\b(?:\w*Payment\w*|\w*Recogniz\w*|\w*Recognition\w*|vision\w*|\w*Ocr\w*|ImageImporter|importer|ingest\w*|coordinator|assistant|tasks|openManualImage|pickImage)\b/i],
  ['采集', /\b(?:\w*Capture\w*|MediaProjection\w*|channels|ChannelSettings|shakeRuntime|screenshots|start\w*Service|bindService|enableChannel|executionLog)\b/i],
  ['网络', /\b(?:java\.net|android\.net|okhttp\w*|retrofit\w*|https?|\w*HttpClient|URL|\w*URLConnection|openConnection|\w*Socket|fetch|cloudBackup|loadUrl)\b/i],
  ['账单', /\b(?:ledger|LedgerApp|\w*Store|\w*Database|SQLite\w*|\w*Dao|\w*Repository|\w*Bill\w*|\w*Record\w*|monthlyBudget|contentResolver|applicationContext)\b/i],
  ['学习', /\b(?:\w*Profile\w*|rememberMerchant\w*|learn\w*|\w*Learning\w*)\b/i],
];
function checkSource(file, source) {
  if (file === 'data/CategoryTree.kt') {
    // 分类图标名与仓库标识符同名，只排除映射右侧的图标字面量。
    source = source.replace(/(\bRegex\("[^"\n]*"\) to )"store"/g, '$1""');
  }
  const code = source.replace(/\bnet\.ankio\.ledger\.(?:capture\b\.?)?/g, '')
    .replace('"web/payment-brands/$asset"', '""');
  for (const [name, pattern] of forbidden) {
    const hit = code.match(pattern);
    assert.ok(!hit, `${file} 触及${name}边界 ${hit?.[0]}`);
  }
}
assert.throws(() => checkSource('data/CategoryTree.kt', 'context.store.read()'), /账单边界 store/);

const routes = [
  ['openPopupEditor', 'PopupEditor(this, popupPreferences.load(), popupPreferences::save).show()'],
  ['previewSavedPopup', 'showPopupPreview(popupPreferences.load())'],
  ['showPopupPreview', 'PopupPreview(pageHost, config, popupContext)'],
];
for (const [name, call] of routes) {
  const body = section(activity, `internal fun ${name}(`, '\n    }');
  assert.ok(body.includes(call), name);
  checkSource(name, body);
}
checkSource('onMain', section(bridge, 'private fun onMain(', '\n    }'));
assert.ok(activity.includes('private val popupPreferences by lazy { ResultPopupPreferences(popupContext) }'));
for (const file of ['ui/PopupEditor.kt', 'ui/PopupPreview.kt', 'capture/ResultCardView.kt',
  'capture/CategoryPickerView.kt', 'data/CategoryTree.kt',
  'capture/ResultCategoryIcon.kt', 'capture/ResultPopupConfig.kt', 'capture/ResultAccountPanel.kt']) {
  let source = kotlin(file);
  if (file.endsWith('ResultAccountPanel.kt')) {
    // 仅复用布局动画和配色，文件前半段是真实账户选择器。
    const start = source.indexOf('internal fun animateResultLayout');
    assert.ok(start >= 0 && source.includes('internal class ResultColors'));
    source = source.slice(start);
  }
  checkSource(file, source);
  if (file.startsWith('ui/')) {
    for (const [, member] of source.matchAll(/\bactivity\s*(?:\?\.|\.|::)\s*(\w+)/g)) {
      assert.ok(['getColor', 'modelPage', 'pageHost', 'popupPreview', 'resources', 'showPopupPreview', 'uiScope']
        .includes(member), `${file} 未审核的 Activity 调用 ${member}`);
    }
  }
  if (!file.endsWith('ResultPopupConfig.kt')) {
    assert.doesNotMatch(source, /\b(?:getSharedPreferences|ResultPopupPreferences|ResultPicker)\b/, file);
  }
}
assert.ok(kotlin('ui/PopupEditor.kt').includes('activity.showPopupPreview(draft)'));
console.log('弹窗设置与已存试播入口的直接依赖检查通过');
