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
            web.run("document.querySelector('[data-category-parent=餐饮]').click()")
            assertEquals("餐饮", web.text("manualCategory"))
            web.await("document.querySelector('.category-children')")
            capture(web, "category-expense-expanded.png")
            assertLayout(web)
            assertExpandedVisible(web)
            web.run("document.querySelector('[data-category=\"餐饮/奶茶咖啡\"]').click()")
            assertEquals("餐饮/奶茶咖啡", web.text("manualCategory"))
            // 点了二级就进金额阶段：分类宫格收起、键盘出现，胶囊回退还能回分类。
            assertEquals("amount", web.text("manualStage"))
            assertLayout(web, "amount")
            web.run("document.querySelector('#manual-stage-cat').click()")
            assertEquals("category", web.text("manualStage"))
            assertEquals("餐饮/奶茶咖啡", web.text("manualCategory"))
            // 回到分类阶段后父级展开状态未知，先确保展开，再点一次验证能收起。
            if (web.value("!!document.querySelector('.category-children')") != "true") {
                web.run("document.querySelector('[data-category-parent=餐饮]').click()")
            }
            web.await("document.querySelector('.category-children')")
            web.run("document.querySelector('[data-category-parent=餐饮]').click()")
            assertTrue(web.value("!document.querySelector('.category-children')") == "true")
        }
    }

    @Test fun incomeChildrenDoNotPushKeyboardOutsidePanel() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web = WebUiProbe(scenario)
            open(web, "income")
            web.run("document.querySelector('[data-category-parent=职业收入]').click()")
            assertEquals("职业收入", web.text("manualCategory"))
            assertExpandedVisible(web)
            assertLayout(web)
            capture(web, "category-income-expanded.png")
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
            web.run("document.querySelector('[data-category-parent=餐饮]').click()")
            assertLayout(web)
            assertExpandedVisible(web)
            // 小屏进金额阶段后，键盘和保存键仍要在面板里。
            web.run("document.querySelector('[data-category=\"餐饮/三餐\"]').click()")
            assertEquals("amount", web.text("manualStage"))
            assertLayout(web, "amount")
            assertTrue("小屏保存文案须完整显示", web.value("(()=>{const e=document.querySelector('.entry-save');return e.scrollWidth<=e.clientWidth+1&&getComputedStyle(e).whiteSpace==='nowrap'})()") == "true")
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
                        (()=>Array.from(document.querySelectorAll('#sheet-content [data-category]')).every(b=>{
                        const icon=b.querySelector('.sheet-row-label>i'),content=icon&&getComputedStyle(icon,'::before').content;
                        return !!icon && content && content!=='none' && content!=='normal' && content!=='""';
                        }))()
                    """.trimIndent()) == "true")
                    assertEquals("餐饮", web.text("readDraft().category"))
                    // 两张卡共用选择器，但选分类只改草稿；落库须分别点击确认记账或保存修改。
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
            web.await("document.getElementById('category-manager')")
            web.run("document.querySelector('[data-category-edit=餐饮]').click()")
            web.await("document.getElementById('category-editor') && document.querySelectorAll('[data-icon-choice]').length>1")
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
                web.await("document.getElementById('category-manager')")
                web.run("""
                    document.querySelector('[data-category-edit=交通]').click();
                    document.getElementById('new-category-name').value='出行费用';
                    document.querySelector('[data-icon-choice=gift]').click();
                    document.getElementById('category-editor').requestSubmit();
                    document.querySelector('[data-category-expand=交通]').click();
                    document.querySelector('[data-category-edit="交通/打车"]').click();
                    document.querySelector('[data-icon-choice=house]').click();
                    document.getElementById('category-editor-back').click();
                """.trimIndent())
                assertEquals(originalIcons.firstOrNull { it.direction == direction && it.path == path }?.icon,
                    app.store.categoryIcons().firstOrNull { it.direction == direction && it.path == path }?.icon)
                web.run("""
                    document.querySelector('[data-category-edit="交通/打车"]').click();
                    document.querySelector('[data-icon-choice=house]').click();
                    document.getElementById('new-category-name').value='网约车辆';
                    document.getElementById('category-editor').requestSubmit();
                """.trimIndent())
                web.await("document.getElementById('category-manager')?.textContent.includes('网约车辆')")
                web.run("""
                    document.querySelector('[data-category-edit="交通/打车"]').click();
                """.trimIndent())
                assertEquals("true", web.value("document.querySelector('[data-icon-choice=house]').getAttribute('aria-pressed')==='true'"))
                capture(web, "category-management-icon-editor.png")
                web.run("document.getElementById('category-editor-back').click()")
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
                assertEquals("出行费用 · 网约车辆", web.text("document.querySelector('#sheet-content [data-category=\"交通/打车\"] .sheet-row-label').textContent"))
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
                web.await("document.querySelector('[data-category-expand=交通]')?.textContent==='出行费用'")
                web.run("document.querySelector('[data-category-type=income]').click()")
                web.await("document.querySelector('[data-category-expand=职业收入]')")
                web.run("closeSheet(false);document.querySelector('#category-grid [data-category-parent=交通]').click()")
                assertEquals("网约车辆", web.text("document.querySelector('#category-grid [data-category=\"交通/打车\"] span').textContent"))
                assertEquals("true", web.value("!!document.querySelector('#category-grid [data-category-parent=交通] .fa-gift') && !!document.querySelector('#category-grid [data-category=\"交通/打车\"] .fa-house')"))
                web.run("""
                    document.getElementById('manage-category').click();
                    document.querySelector('[data-category-expand=交通]').click();
                    document.querySelector('[data-category-edit="交通/打车"]').click();
                    document.querySelector('[data-icon-choice=""]').click();
                    document.getElementById('category-editor').requestSubmit();
                """.trimIndent())
                web.await("document.querySelector('[data-category-edit=\"交通/打车\"]')?.parentElement.querySelector('.fa-taxi')")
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

    private fun open(web: WebUiProbe, type: String) {
        web.ready()
        web.run("closeManual(false);beginManual();document.querySelector('#manual-type [data-type=$type]').click()")
        web.await("manualOpen && !document.querySelector('#manual-panel').classList.contains('fluid-active')")
    }

    private fun assertExpandedVisible(web: WebUiProbe) {
        assertTrue("展开后父级和第一行二级须同时可见：" + geometry(web), web.value("""
            (()=>{const g=document.querySelector('#category-grid').getBoundingClientRect(),
            c=document.querySelector('.category-children button').getBoundingClientRect(),
            p=document.querySelector('[data-category-parent][aria-expanded=true]').getBoundingClientRect();
            return p.top>=g.top-1 && c.bottom<=g.bottom+1})()
        """.trimIndent()) == "true")
    }

    /** 分类阶段只看分类区，金额阶段才看键盘；两阶段各自都要装得下、且不越出面板。 */
    private fun assertLayout(web: WebUiProbe, stage: String = "category") {
        val expectation = if (stage == "category") """
            (()=>{const g=document.querySelector('#category-grid').getBoundingClientRect(),
            k=document.querySelector('.entry-keyboard'),
            p=document.querySelector('#manual-panel').getBoundingClientRect(),
            f=document.querySelector('#manual-form');
            if(!k||getComputedStyle(k).display!=='none')return false;
            return g.height>=64 && g.bottom<=p.bottom+1 && f.scrollHeight<=f.clientHeight+1})()
        """ else """
            (()=>{const k=document.querySelector('.entry-keyboard').getBoundingClientRect(),
            s=document.querySelector('.entry-save').getBoundingClientRect(),
            p=document.querySelector('#manual-panel').getBoundingClientRect();
            return k.height>=120 && k.bottom<=p.bottom+1 && s.bottom<=p.bottom+1})()
        """
        assertTrue("${'$'}stage 阶段布局不成立：" + geometry(web), web.value(expectation.trimIndent()) == "true")
    }

    private fun geometry(web: WebUiProbe) = web.text("""
        JSON.stringify(['#manual-panel','#manual-form','.entry-import','#category-grid','.category-children','.entry-keyboard'].map(s=>{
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
