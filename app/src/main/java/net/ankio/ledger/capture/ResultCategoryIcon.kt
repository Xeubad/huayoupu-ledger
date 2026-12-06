package net.ankio.ledger.capture

import android.content.Context
import android.graphics.drawable.Drawable
import net.ankio.ledger.R
import net.ankio.ledger.data.CategoryIcons

internal fun ResultColors.categoryPictogram(context: Context, category: String, customIcon: String?): Drawable {
    // 沿用手动记账页的内置图案，子类别继承父类别图标，自定义类别用标签标记。
    val parent = category.substringBefore('/').substringBefore('／').trim()
    val resource = CategoryIcons.choices[customIcon]?.drawable ?: when (parent) {
        "餐饮" -> R.drawable.category_utensils
        "交通" -> R.drawable.category_bus
        "购物" -> R.drawable.category_bag_shopping
        "娱乐" -> R.drawable.category_gamepad
        "居住" -> R.drawable.category_house
        "医疗" -> R.drawable.category_plus
        "教育" -> R.drawable.category_graduation_cap
        "服饰" -> R.drawable.category_shirt
        "日用" -> R.drawable.category_basket_shopping
        "通讯" -> R.drawable.category_phone
        "人情", "礼物" -> R.drawable.category_gift
        "其他", "其他收入" -> R.drawable.category_ellipsis
        "工资", "薪资" -> R.drawable.category_briefcase
        "公积金" -> R.drawable.category_briefcase
        "奖金" -> R.drawable.category_trophy
        "基金股票" -> R.drawable.category_chart_line
        "利息" -> R.drawable.category_chart_line
        "其他收益" -> R.drawable.category_ellipsis
        "奖金" -> R.drawable.category_trophy
        "退款" -> R.drawable.category_rotate_left
        "理财收益" -> R.drawable.category_chart_line
        "报销入账" -> R.drawable.category_file_invoice
        "兼职外快" -> R.drawable.category_laptop
        else -> R.drawable.category_tag
    }
    return requireNotNull(context.getDrawable(resource)).mutate().apply {
        setTint(if (dark) 0xff8ce5c8.toInt() else 0xff278b75.toInt())
    }
}
