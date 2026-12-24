package io.yamsergey.dta.present.network

/** [DataNode] trees from XML and form bodies; null when the text is not one. JSON: [DataTrees] (dta-present-core). */
object MarkupTrees {
    fun xml(text: String): DataNode? {
        val root = BodyFormats.parseXml(text) ?: return null
        return element(root, "/${root.name}")
    }

    private fun element(e: XmlElement, path: String): DataNode {
        val children = ArrayList<DataNode>()
        e.attributes.forEach { (k, v) -> children += DataNode("@$k", NodeKind.ATTRIBUTE, DataTrees.quote(v), emptyList(), "$path/@$k", v) }
        val counts = e.children.groupingBy { it.name }.eachCount()
        val seen = HashMap<String, Int>()
        e.children.forEach { child ->
            val n = seen.merge(child.name, 1, Int::plus)!!
            val step = if (counts.getValue(child.name) > 1) "${child.name}[$n]" else child.name
            children += element(child, "$path/$step")
        }
        val value = if (e.text.isNotEmpty()) DataTrees.quote(e.text) else null
        if (e.text.isNotEmpty() && e.children.isNotEmpty()) children += DataNode("#text", NodeKind.STRING, value, emptyList(), "$path/text()", e.text)
        val copy = if (e.children.isEmpty() && e.attributes.isEmpty()) e.text else BodyFormats.prettyXmlOf(e)
        return DataNode(e.name, NodeKind.ELEMENT, if (e.children.isEmpty()) value else null, children, path, copy)
    }

    fun form(text: String): DataNode? {
        val fields = BodyFormats.formFields(text)
        if (fields.isEmpty()) return null
        val children = fields.map { (k, v) -> DataNode(k, NodeKind.STRING, DataTrees.quote(v), emptyList(), DataTrees.member("$", k), v) }
        return DataNode("$", NodeKind.OBJECT, null, children, "$", text)
    }
}
