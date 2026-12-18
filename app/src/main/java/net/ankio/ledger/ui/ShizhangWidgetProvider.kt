package net.ankio.ledger.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import net.ankio.ledger.R
import net.ankio.ledger.core.Money
import net.ankio.ledger.data.LedgerReadView
import net.ankio.ledger.ledger
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 桌面小组件：展示本月支出、今日支出、月预算余缺，并提供一键进入记账页的快捷按钮。 */
class ShizhangWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateWidgets(context, appWidgetManager, appWidgetIds)
    }

    companion object {
        private val MONTH_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM")

        fun refreshAll(context: Context) {
            runCatching {
                val appContext = context.applicationContext
                val manager = AppWidgetManager.getInstance(appContext) ?: return
                val ids = manager.getAppWidgetIds(ComponentName(appContext, ShizhangWidgetProvider::class.java))
                if (ids.isNotEmpty()) updateWidgets(appContext, manager, ids)
            }
        }

        private fun updateWidgets(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val today = LocalDate.now()
            val month = today.format(MONTH_FORMAT)
            val app = context.applicationContext.ledger
            var monthExpense = 0L
            var todayExpense = 0L
            var budgetCents = 0L
            if (app.ledgerReady) {
                runCatching {
                    val summary = LedgerReadView(app.store).summary(month)
                    monthExpense = summary.optJSONObject("totals")?.optLong("expense", 0L) ?: 0L
                    val days = summary.optJSONArray("days")
                    if (days != null) {
                        for (i in 0 until days.length()) {
                            val row = days.optJSONObject(i) ?: continue
                            if (row.optInt("day") == today.dayOfMonth && row.optString("direction") == "EXPENSE") {
                                todayExpense += row.optLong("amount", 0L)
                            }
                        }
                    }
                    budgetCents = app.monthlyBudget.cents()
                }
            }
            val budgetText = when {
                budgetCents <= 0L -> "点卡片设预算"
                monthExpense > budgetCents -> "已超 ¥${Money.display(monthExpense - budgetCents)}"
                else -> "剩 ¥${Money.display(budgetCents - monthExpense)}"
            }
            val openHomeIntent = PendingIntent.getActivity(
                context, 101,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val quickAddIntent = PendingIntent.getActivity(
                context, 102,
                Intent(context, MainActivity::class.java)
                    .setAction(MainActivity.OPEN_MANUAL)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            for (id in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_shizhang_summary).apply {
                    setTextViewText(R.id.widget_title, "拾账 · ${today.monthValue}月支出")
                    setTextViewText(R.id.widget_month_amount, "¥ ${Money.display(monthExpense)}")
                    setTextViewText(R.id.widget_today, "今日 ¥${Money.display(todayExpense)}")
                    setTextViewText(R.id.widget_budget, budgetText)
                    setOnClickPendingIntent(R.id.widget_root, openHomeIntent)
                    setOnClickPendingIntent(R.id.widget_quick_add, quickAddIntent)
                }
                manager.updateAppWidget(id, views)
            }
        }
    }
}
