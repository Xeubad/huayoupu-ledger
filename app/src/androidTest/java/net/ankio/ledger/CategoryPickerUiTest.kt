package net.ankio.ledger

import android.graphics.Bitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.data.CategoryIcons
import net.ankio.ledger.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 用实际 WebView 的布局边界验收，避免仅检查 DOM 存在却漏掉键盘遮挡。 */
@RunWith(AndroidJUnit4::class)
class CategoryPickerUiTest {
    @Test fun expenseChildrenAreVisibleImmediatelyAndParentRemainsSelectable() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            open(web, "expense")
            assertLayout(web, keyboardVisible = false, canSave = false)
            web.clickRecordControl("#manual-amount")
            assertLayout(web, keyboardVisible = true, canSave = false)
            web.clickRecordControl("#manual .entry-keyboard [aria-label=\"1\"]")
            web.run("""
                const note=document.getElementById('manual-note');
                note.value='先填后选';note.dispatchEvent(new Event('input',{bubbles:true}));
            """.trimIndent())
            assertEquals("true", web.value("LedgerUI.back()"))
            web.clickRecordControl("#category-grid [data-category-parent=餐饮]")
            assertEquals("餐饮", web.text("manualCategory"))
            web.await("document.querySelector('.category-children')")
            capture(web, "category-expense-expanded.png")
            assertLayout(web, keyboardVisible = false, canSave = true)
            assertExpandedVisible(web)
            web.clickRecordControl("#category-grid [data-category=\"餐饮/奶茶咖啡\"]")
            assertEquals("餐饮/奶茶咖啡", web.text("manualCategory"))
            assertLayout(web, keyboardVisible = true, canSave = true)
            web.clickRecordControl("#manual .entry-keyboard [aria-label=\"2\"]")
            web.clickRecordControl("#manual-type [data-type=income]")
            assertEquals("income", web.text("manualType"))
            assertLayout(web, keyboardVisible = false, canSave = true)
            assertInputPreserved(web)
            web.clickRecordControl("#manual-type [data-type=expense]")
            assertEquals("餐饮/奶茶咖啡", web.text("manualCategory"))
            assertInputPreserved(web)
            web.clickRecordControl("#category-grid [data-category-parent=餐饮]")
            web.await("document.querySelector('#category-grid .category-children [data-category=餐饮]')")
            assertEquals("餐饮/奶茶咖啡", web.text("manualCategory"))
            web.clickRecordControl("#category-grid .category-children [data-category=餐饮]")
            assertEquals("餐饮", web.text("manualCategory"))
            assertInputPreserved(web)
            web.clickRecordControl("#category-grid [data-category-parent=餐饮]")
            assertTrue(web.value("!document.querySelector('#category-grid .category-children')") == "true")
            web.assertManualControls(keyboardVisible = true, canSave = true)
            assertEquals("true", web.value("LedgerUI.back()"))
            web.assertManualControls(keyboardVisible = false, canSave = true)
            assertInputPreserved(web)
            assertEquals("餐饮", web.text("manualCategory"))
            assertEquals("true", web.value("LedgerUI.back()"))
            web.await("!manualOpen && !manualClosing && document.getElementById('manual-panel').hidden")
        }
    }

    @Test fun incomeChildrenDoNotPushKeyboardOutsidePanel() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            open(web, "income")
            web.clickRecordControl("#category-grid [data-category-parent=职业收入]")
            assertEquals("职业收入", web.text("manualCategory"))
            assertExpandedVisible(web)
            assertLayout(web, keyboardVisible = false, canSave = false)
            capture(web, "category-income-expanded.png")
            web.clickRecordControl("#category-grid .category-children [data-category=职业收入]")
            assertLayout(web, keyboardVisible = true, canSave = false)
        }
    }

    @Test fun shortPhoneKeepsCategoryChoicesAndSaveReachable() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            open(web, "expense")
            // 改变真实 WebView 视口以触发小屏媒体查询，不修改模拟器的系统显示设置。
            scenario.onActivity { activity ->
                val density = activity.resources.displayMetrics.density
                activity.webView.layoutParams = activity.webView.layoutParams.apply {
                    height = (620 * density).toInt()
                    width = (320 * density).toInt()
                }
            }
            web.await("innerHeight<=621 && innerWidth<=321")
            web.clickRecordControl("#category-grid [data-category-parent=餐饮]")
            assertLayout(web, keyboardVisible = false, canSave = false)
            assertExpandedVisible(web)
            web.clickRecordControl("#category-grid [data-category=\"餐饮/三餐\"]")
            assertEquals("餐饮/三餐", web.text("manualCategory"))
            assertLayout(web, keyboardVisible = true, canSave = false)
            assertTrue("小屏保存文案须完整显示", web.value("""
                (()=>{const e=document.querySelector('#manual .manual-actions .entry-save'),text=document.createRange();
                text.selectNodeContents(e);
                return e.textContent.trim()==='保存入账' && text.getClientRects().length===1 &&
                    e.scrollWidth<=e.clientWidth+1 && e.scrollHeight<=e.clientHeight+1})()
            """.trimIndent()) == "true")
            web.clickRecordControl("#manual .entry-keyboard [aria-label=\"1\"]")
            assertLayout(web, keyboardVisible = true, canSave = true)
            capture(web, "category-short-phone.png")
        }
    }

    @Test fun everyBuiltInChildHasAnAvailableIconAndCustomChildrenFallbackToParent() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            open(web, "expense")
            assertTrue("每个内置二级按钮都须有本地图标", web.value("""
                (()=>{for(const type of ['expense','income']){
                document.querySelector('#manual-type [data-type='+type+']').click();
                for(const group of categoryGroups(type)){
                if(!group.children.length)continue;
                Array.from(document.querySelectorAll('[data-category-parent]')).find(e=>e.dataset.categoryParent===group.name).click();
                const buttons=Array.from(document.querySelectorAll('.category-child'));
                if(buttons.length<group.children.length || buttons.some(b=>{
                const icon=b.querySelector('i'),content=icon&&getComputedStyle(icon,'::before').content;
                return !content || content==='none' || content==='normal' || content==='\"\"'
                }))return false;
                // 文字被压成竖排或溢出按钮时同样视为失败。
                if(buttons.some(b=>b.scrollHeight>b.clientHeight+1||b.scrollWidth>b.clientWidth+1))return false;
                }}return true})()
            """.trimIndent()) == "true")
            assertEquals("mug-saucer", web.text("iconForCategory('餐饮/奶茶咖啡')"))
            assertEquals("briefcase", web.text("iconForCategory('职业收入/薪资')"))
            assertEquals("utensils", web.text("iconForCategory('餐饮/自定义分类')"))
        }
    }

    @Test fun reviewAndPostedCardsCanChangeToAnotherSecondaryCategoryBeforeSaving() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<LedgerApp>()
        val now = System.currentTimeMillis()
        val review = (app.store.ingest(
            net.ankio.ledger.core.Capture(net.ankio.ledger.core.Source.IMAGE, "synthetic", "合成待确认分类验证", now),
            net.ankio.ledger.core.ParsedBill(2250, net.ankio.ledger.core.Direction.EXPENSE, "合成待确认商户", "餐饮", now, "CATEGORY-${java.util.UUID.randomUUID()}", true, ""),
            requireReview = true
        ) as net.ankio.ledger.data.IngestResult.Saved).record
        val posted = app.store.saveEdited(net.ankio.ledger.data.LedgerRecord(
            capture = net.ankio.ledger.core.Capture(net.ankio.ledger.core.Source.MANUAL, "manual", "", now),
            bill = net.ankio.ledger.core.ParsedBill(4800, net.ankio.ledger.core.Direction.EXPENSE, "合成详情商户", "餐饮", now, null, true, ""),
            state = net.ankio.ledger.core.RecordState.POSTED
        ), selectedAccountUid = null, accountSelectionSpecified = true)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                for ((name, record) in listOf("review" to review, "detail" to posted)) {
                    web.run("closeManual(false);closeSheet(false);refresh();openRecord(${record.id})")
                    web.await("recordPanelOpen && !document.querySelector('.fluid-active,.fluid-pending')")
                    assertEquals(record.state.name, web.text("draft.state"))
                    capture(web, "category-$name-card.png")
                    web.run("document.getElementById('category').click()")
                    web.await("document.getElementById('sheet').open && !document.querySelector('.fluid-active,.fluid-pending')")
                    assertTrue("详情分类弹层的一级、二级选项都须显示本地图标", web.value("""
                        (()=>{const grid=document.getElementById('record-category-grid');
                        const buttons=Array.from(grid.querySelectorAll('.category-choice'));
                        return !!grid.querySelector('[data-category-parent]') && !!grid.querySelector('.category-child') && buttons.every(b=>{
                        const icon=b.querySelector('i'),content=icon&&getComputedStyle(icon,'::before').content;
                        return !!icon && content && content!=='none' && content!=='normal' && content!=='""';
                        })})()
                    """.trimIndent()) == "true")
                    assertEquals("餐饮", web.text("readDraft().category"))
                    // 两张卡共用选择器，但选分类只改草稿；落库须分别点击确认记账或保存修改。
                    web.run("document.querySelector('#record-category-grid [data-category-parent=交通]').click()")
                    web.await("""document.querySelector('#record-category-grid [data-category="交通/打车"]')""")
                    assertEquals("餐饮", web.text("readDraft().category"))
                    web.run("document.querySelector('#sheet-content [data-category=\"交通/打车\"]').scrollIntoView({block:'center'})")
                    web.await("(()=>{const b=document.querySelector('#sheet-content [data-category=\"交通/打车\"]').getBoundingClientRect(),s=document.querySelector('#sheet-content').getBoundingClientRect();return b.top>=s.top&&b.bottom<=s.bottom})()")
                    capture(web, "category-$name-picker.png")
                    web.run("document.querySelector('#sheet-content [data-category=\"交通/打车\"]').click()")
                    web.await("!document.getElementById('sheet').open && !sheetClosing")
                    assertEquals("交通/打车", web.text("readDraft().category"))
                    assertEquals("餐饮", app.store.get(record.id)!!.bill.category)
                    assertEquals(record.state, app.store.get(record.id)!!.state)
                    capture(web, "category-$name-changed.png")
                    web.run("document.getElementById('import-form').requestSubmit()")
                    web.await("!recordPanelOpen && !recordPanelClosing")
                    val saved = app.store.get(record.id)!!
                    assertEquals("交通/打车", saved.bill.category)
                    assertEquals(net.ankio.ledger.core.RecordState.POSTED, saved.state)
                    assertEquals(record.bill.amountCents, saved.bill.amountCents)
                }
            }
        } finally {
            app.store.delete(review.id);app.store.delete(posted.id);app.changed()
        }
    }

    @Test fun everyIconChoiceRendersInThePicker() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            web.ready()
            web.run("go('settings');document.getElementById('category-management-entry').click()")
            openCategoryAction(web, "餐饮", "icon")
            web.await("document.querySelectorAll('#category-editor [data-icon-choice]').length>1")
            // 候选数量与数据层一致，且每个图标都能从打包字体渲染出字形，防止只加数据忘了字体。
            assertTrue(web.value("""
                (()=>{const buttons=Array.from(document.querySelectorAll('[data-icon-choice]'));
                return buttons.length===${CategoryIcons.choices.size + 1} && buttons.every(b=>{
                const icon=b.querySelector('i'),content=icon&&getComputedStyle(icon,'::before').content;
                return !!content&&content!=='none'&&content!=='normal'&&content!=='""';
                })})()
            """.trimIndent()) == "true")
        }
    }

    @Test fun builtInNamesCanBeEditedFromSettingsAndStillSelectTheSameBillCategory() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<LedgerApp>()
        val direction = net.ankio.ledger.core.Direction.EXPENSE
        val path = "交通/打车"
        val now = System.currentTimeMillis()
        val posted = app.store.saveEdited(net.ankio.ledger.data.LedgerRecord(
            capture = net.ankio.ledger.core.Capture(net.ankio.ledger.core.Source.MANUAL, "manual", "", now),
            bill = net.ankio.ledger.core.ParsedBill(4800, direction, "合成出行商户", path, now, null, true, ""),
            state = net.ankio.ledger.core.RecordState.POSTED
        ), selectedAccountUid = null, accountSelectionSpecified = true)
        val originalNames = app.store.categoryRenames()
        val originalIcons = app.store.categoryIcons()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario)
                web.ready()
                web.run("go('settings');document.getElementById('category-management-entry').click()")
                renameBuiltIn(web, "交通", "出行费用")
                setCategoryIcon(web, "交通", "gift")
                web.run("document.querySelector('[data-category-expand=交通]').click()")
                openCategoryAction(web, path, "icon")
                web.run("document.querySelector('[data-icon-choice=house]').click()")
                web.await("document.querySelector('[data-icon-choice=house][aria-pressed=true]')")
                cancelIconEditor(web, path)
                assertEquals(originalIcons.firstOrNull { it.direction == direction && it.path == path }?.icon,
                    app.store.categoryIcons().firstOrNull { it.direction == direction && it.path == path }?.icon)
                renameBuiltIn(web, path, "网约车辆")
                setCategoryIcon(web, path, "house")
                openCategoryAction(web, path, "icon")
                assertEquals("true", web.value("document.querySelector('[data-icon-choice=house]').getAttribute('aria-pressed')==='true'"))
                capture(web, "category-management-icon-editor.png")
                cancelIconEditor(web, path)
                capture(web, "category-management-custom-icons.png")
                scenario.recreate()
                web.ready()
                web.run("go('ledger');openRecord(${posted.id})")
                web.await("document.querySelector('#category .record-select-value')?.textContent==='出行费用/网约车辆'")
                assertEquals("true", web.value("!!document.querySelector('#category .fa-house')"))
                assertEquals(path, web.text("readDraft().category"))
                web.run("""
                    document.getElementById('category').click();
                """.trimIndent())
                assertEquals("出行费用", web.text("document.querySelector('#record-category-grid [data-category-parent=交通] span').textContent"))
                assertEquals("网约车辆", web.text("""document.querySelector('#record-category-grid [data-category="交通/打车"] span').textContent"""))
                assertEquals("true", web.value("!!document.querySelector('#sheet-content [data-category=\"交通/打车\"] .fa-house')"))
                web.run("""
                    closeSheet(false);closeRecordPanel(false);go('stats');
                    document.querySelector('#stats-type [data-type=expense]').click();
                    document.querySelector('#stats-reimbursement [data-reimbursement=""]').click();
                    document.querySelector('#stats-period [data-period=month]').click();
                    document.getElementById('stats-range').click();
                    document.getElementById('stats-pick-date').value=localTime($now).slice(0,10);
                    document.getElementById('stats-pick-apply').click();
                    closeSheet(false);
                """.trimIndent())
                web.await("document.querySelector('[data-ranking-category=交通] .category-name')?.textContent==='出行费用'")
                assertEquals("true", web.value("!!document.querySelector('[data-ranking-category=交通] .fa-gift')"))
                web.run("document.querySelector('[data-ranking-category=交通]').click()")
                web.await("document.querySelector('[data-category-record=\"${posted.id}\"]') || document.querySelector('[data-breakdown=\"交通/打车\"]')")
                web.run("closeSheet(false);beginManual();document.getElementById('manage-category').click()")
                web.await("document.querySelector('#category-manager [data-category-open=交通] span')?.textContent==='出行费用'")
                web.run("document.querySelector('#category-manager [data-kind=income]').click()")
                web.await("document.querySelector('#category-manager [data-kind=income][aria-pressed=true]') && document.querySelector('[data-category-expand=职业收入]')")
                web.run("document.getElementById('category-back').click()")
                web.await("manualOpen && !document.getElementById('sheet').open && !sheetClosing")
                web.run("document.querySelector('#category-grid [data-category-parent=交通]').click()")
                assertEquals("网约车辆", web.text("document.querySelector('#category-grid [data-category=\"交通/打车\"] span').textContent"))
                assertEquals("true", web.value("!!document.querySelector('#category-grid [data-category-parent=交通] .fa-gift') && !!document.querySelector('#category-grid [data-category=\"交通/打车\"] .fa-house')"))
                web.run("document.getElementById('manage-category').click()")
                web.await("document.querySelector('#category-manager [data-category-expand=交通]')")
                web.run("document.querySelector('[data-category-expand=交通]').click()")
                setCategoryIcon(web, path, "", "taxi")
                assertEquals("网约车辆", web.text("document.querySelector('[data-category-open=\"$path\"] span').textContent"))
                assertEquals(path, app.store.get(posted.id)!!.bill.category)
            }
        } finally {
            for (key in listOf("交通", path)) {
                val original = originalNames.firstOrNull { it.direction == direction && it.path == key }
                val icon = originalIcons.firstOrNull { it.direction == direction && it.path == key }?.icon
                app.store.editCategory(direction, key, original?.name ?: key.substringAfterLast('/'), icon)
            }
            app.store.delete(posted.id)
            app.changed()
        }
    }

    private fun openCategoryAction(web: WebUiProbe, path: String, action: String) {
        val row = "#category-manager [data-category-open=\"$path\"]"
        web.await("document.querySelector('$row:enabled')")
        web.run("document.querySelector('$row').click()")
        web.await("document.querySelector('#category-manager #category-$action:enabled')")
        web.run("document.getElementById('category-$action').click()")
        web.await("document.querySelector('#category-manager #category-editor') && document.querySelector('#save-category:enabled')")
    }

    private fun renameBuiltIn(web: WebUiProbe, path: String, name: String) {
        openCategoryAction(web, path, "rename")
        web.run("document.getElementById('new-category-name').value='$name';document.getElementById('save-category').click()")
        web.await("document.querySelector('[data-category-open=\"$path\"] span')?.textContent==='$name'")
    }

    private fun setCategoryIcon(web: WebUiProbe, path: String, choice: String, expected: String = choice) {
        openCategoryAction(web, path, "icon")
        web.run("document.querySelector('[data-icon-choice=\"$choice\"]').click()")
        web.await("document.querySelector('[data-icon-choice=\"$choice\"][aria-pressed=true]')")
        web.run("document.getElementById('save-category').click()")
        web.await("document.querySelector('[data-category-open=\"$path\"] .fa-$expected')")
    }

    private fun cancelIconEditor(web: WebUiProbe, path: String) {
        web.run("document.getElementById('category-editor-back').click()")
        web.await("document.querySelector('#category-manager #category-icon')")
        web.run("document.getElementById('category-back').click()")
        web.await("document.querySelector('#category-manager [data-category-open=\"$path\"]')")
    }

    private fun open(web: WebUiProbe, type: String) {
        web.ready()
        web.run("closeManual(false);beginManual();document.querySelector('#manual-type [data-type=$type]').click()")
        web.await("manualOpen && !document.querySelector('.fluid-pending,.fluid-active')")
    }

    private fun assertExpandedVisible(web: WebUiProbe) {
        assertTrue("展开后父级和第一行二级须同时可见：" + geometry(web), web.value("""
            (()=>{const grid=document.querySelector('#category-grid'),g=grid.getBoundingClientRect();
            return ['[data-category-parent][aria-expanded=true]','.category-children button'].every(selector=>{
                const e=grid.querySelector(selector),r=e.getBoundingClientRect();
                return r.top>=g.top-1 && r.bottom<=g.bottom+1 &&
                    e.contains(document.elementFromPoint(r.left+r.width/2,r.top+r.height/2));
            })})()
        """.trimIndent()) == "true")
    }

    private fun assertInputPreserved(web: WebUiProbe) {
        assertEquals("12", web.text("document.getElementById('manual-amount').value"))
        assertEquals("先填后选", web.text("document.getElementById('manual-note').value"))
    }

    // 同一表单同时排布金额、分类和键盘；矮屏允许滚动，但保存键必须能真正点到。
    private fun assertLayout(web: WebUiProbe, keyboardVisible: Boolean, canSave: Boolean) {
        web.assertManualControls(keyboardVisible, canSave)
        assertTrue("单页布局或保存键不可达：" + geometry(web), web.value("""
            (()=>{
                const scroll=document.querySelector('#manual-form .manual-scroll'),frame=scroll.getBoundingClientRect();
                const amount=scroll.querySelector('#manual-amount'),grid=scroll.querySelector('#category-grid');
                const save=document.querySelector('#manual .manual-actions .entry-save'),s=save.getBoundingClientRect();
                const choice=grid.querySelector('[data-category-parent]');
                if(![amount,choice].every(e=>e && !e.disabled && e.offsetWidth>0 && e.offsetHeight>0 && getComputedStyle(e).visibility==='visible'))return false;
                if(grid.clientHeight<64 || amount.getBoundingClientRect().bottom>grid.getBoundingClientRect().top+1 || frame.bottom>s.top+1)return false;
                if(scroll.scrollHeight>scroll.clientHeight+1 && !['auto','scroll'].includes(getComputedStyle(scroll).overflowY))return false;
                const before=scroll.scrollTop;
                try {
                    scroll.scrollTop=0;
                    const a=amount.getBoundingClientRect();
                    if(a.top<frame.top-1 || !amount.contains(document.elementFromPoint(a.left+a.width/2,a.top+a.height/2)))return false;
                    scroll.scrollTop=scroll.scrollHeight;
                    return grid.getBoundingClientRect().bottom<=frame.bottom+1 && Math.abs(save.getBoundingClientRect().top-s.top)<1 &&
                        save.contains(document.elementFromPoint(s.left+s.width/2,s.top+s.height/2));
                } finally { scroll.scrollTop=before }
            })()
        """.trimIndent()) == "true")
    }

    private fun geometry(web: WebUiProbe) = web.text("""
        JSON.stringify(['#manual-panel','#manual-form','.manual-scroll','#category-grid','.category-children','.manual-actions .entry-save','.entry-keyboard'].map(s=>{
        const e=document.querySelector(s);if(!e)return [s,null];const r=e.getBoundingClientRect(),c=getComputedStyle(e);
        return [s,{top:r.top,bottom:r.bottom,height:r.height,client:e.clientHeight,scroll:e.scrollHeight,overflow:c.overflowY,display:c.display}]}))
    """.trimIndent())

    private fun capture(web: WebUiProbe, name: String) {
        // evaluateJavascript 完成并不代表屏幕已合成新画面，等待真实绘制后再截图。
        web.run("window.categoryCaptureReady=false;requestAnimationFrame(()=>requestAnimationFrame(()=>window.categoryCaptureReady=true))")
        web.await("window.categoryCaptureReady && !document.querySelector('.toast.show')")
        android.os.SystemClock.sleep(1_000)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("无法截取模拟器画面")
        try { instrumentation.targetContext.openFileOutput(name, 0).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
}

internal fun WebUiProbe.assertManualControls(keyboardVisible: Boolean, canSave: Boolean) {
    await("manualOpen && !manualClosing && !document.querySelector('.fluid-pending,.fluid-active,.sheet-closing')")
    assertEquals("手记键盘展开状态或常驻保存键不符，展开=$keyboardVisible，可保存=$canSave", "true", value("""
        (()=>{
            const form=document.getElementById('manual-form'),panel=document.getElementById('manual-panel').getBoundingClientRect();
            const pad=form.querySelector('.entry-keyboard'),save=form.querySelector('.manual-actions .entry-save');
            function visible(e){
                const r=e.getBoundingClientRect(),style=getComputedStyle(e);
                return r.width>0 && r.height>0 && style.visibility==='visible' && Number(style.opacity)>0 &&
                    r.top>=Math.max(panel.top,0)-1 && r.bottom<=Math.min(panel.bottom,innerHeight)+1 &&
                    e.contains(document.elementFromPoint(r.left+r.width/2,r.top+r.height/2));
            }
            if(!visible(save) || save.disabled!==${!canSave} || pad.hidden!==${!keyboardVisible})return false;
            if(form.querySelector('#manual-amount').getAttribute('aria-expanded')!=='$keyboardVisible')return false;
            if(pad.hidden)return pad.getClientRects().length===0;
            const key=pad.querySelector('[aria-label="1"]'),bounds=pad.getBoundingClientRect();
            return !key.disabled && visible(key) && save.getBoundingClientRect().bottom<=bounds.top+1 &&
                bounds.bottom<=Math.min(panel.bottom,innerHeight)+1;
        })()
    """.trimIndent()))
}
