package net.ankio.ledger.data

import java.time.LocalDate
import java.time.ZoneId

internal data class CategoryTransfer(
    val kind: String,
    val source: Key,
    val target: Key? = null,
    val newName: String? = null,
    val includeChildren: Boolean = false,
    val from: LocalDate? = null,
    val through: LocalDate? = null
) {
    fun bounds(zone: ZoneId) = from?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() to
        through?.plusDays(1)?.atStartOfDay(zone)?.toInstant()?.toEpochMilli()

    fun mapping(tree: List<CategoryNode>): Map<String, String> {
        // 旧目录可能同时存在一级「会员/通讯」与「会员」下的「通讯」，不能按显示顺序选中其一。
        val entries = tree.flatMap { listOf(it) + it.children }
        val byKey = entries.groupBy { it.key }
        fun unique(key: Key): CategoryNode = requireNotNull(byKey[key]?.singleOrNull()) { "分类不存在或路径冲突" }
        val node = unique(source)
        require(target == null || target.direction == source.direction) { "分类方向不一致" }
        if (kind == "RENAME" || includeChildren) node.children.forEach { unique(it.key) }
        if (kind == "DELETE") return emptyMap()
        val destination = target?.let { unique(it) }
        require(destination == null || !destination.effectiveDisabled && destination.key != source) { "目标分类不可用" }
        if (kind == "BILLS") {
            requireNotNull(target)
            require(from == null || through == null || from <= through) { "日期范围无效" }
            val paths = if (includeChildren) listOf(node) + node.children else listOf(node)
            return paths.filter { it.key != target }.associate { it.key.path to target.path }
        }

        require(!node.builtIn && !CategoryState.isLocked(source.direction, source.path)) { "仅支持自定义分类" }
        node.parentKey?.let { unique(it) }
        val parent = when (kind) {
            "RENAME" -> {
                require(target == null && newName != null && newName != node.localName)
                node.parentKey?.let { unique(it) }
            }
            "PROMOTE" -> {
                require(node.parentKey != null && target == null)
                null
            }
            "DEMOTE", "REPARENT" -> {
                require((kind == "DEMOTE") == (node.parentKey == null) && node.children.isEmpty()) { "层级不符合要求" }
                require(destination != null && destination.parentKey == null && destination.key != node.parentKey) { "请选择新的一级分类" }
                destination
            }
            else -> error("未知操作")
        }
        val name = if (kind == "RENAME") requireNotNull(newName) else node.localName
        CustomCategory(name, source.direction, parent?.key?.path).validate()
        require('／' !in name && name.none { it.isISOControl() }) { "分类名称无效" }
        val all = entries.filter { it.key != source }
        require(all.none { !it.builtIn && it.localName == name }) { "自定义分类已存在" }
        val siblings = parent?.children ?: tree
        val labels = setOf(name, if (node.label == node.localName) name else node.label)
        require(siblings.none { it.key != source && (it.localName in labels || it.label in labels) }) { "分类名或别名重复" }
        val path = if (parent == null) name else "${parent.key.path}/$name"
        val result = linkedMapOf(source.path to path)
        node.children.forEach { result[it.key.path] = "$path/${it.localName}" }
        require(all.none { it.key.path in result.values }) { "分类路径冲突" }
        // 目录中存在带斜杠的一级名称，规范名和别名组合都不能与它混淆。
        val roots = tree.flatMap { listOf(it.key.path, it.label) }.toSet()
        fun checkPair(parentNames: Set<String>, children: Set<String>) {
            require(parentNames.none { p -> children.any { c -> "$p/$c" in roots } }) { "与一级分类重名" }
        }
        if (parent != null) checkPair(setOf(parent.key.path, parent.label), labels)
        node.children.forEach { checkPair(labels, setOf(it.localName, it.label)) }
        return result
    }
}

internal val CategoryNode.localName: String
    get() = parentKey?.let { key.path.removePrefix("${it.path}/") } ?: key.path

internal fun validateCategoryOrder(siblings: List<CategoryNode>, names: List<String>, ambiguous: Set<String> = emptySet()) {
    require(siblings.size == names.size && names.toSet() == siblings.map { it.localName }.toSet()) { "分类列表已变化" }
    siblings.forEachIndexed { index, node ->
        val fixed = node.effectiveDisabled || node.key.path in ambiguous
        require(!fixed || node.localName == names[index]) { "封存或路径冲突的分类位置不可调整" }
    }
}
