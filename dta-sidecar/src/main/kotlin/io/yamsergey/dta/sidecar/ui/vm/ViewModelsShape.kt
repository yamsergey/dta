package io.yamsergey.dta.sidecar.ui.vm

/** What the ViewModels list says, to tell one read from the next: it is built again only when this changed (D-400). */
val ViewModelListModel.State.shape: Any get() {
    fun said(groups: List<ViewModelListModel.Group>) = groups.map { g -> g.title to g.items.map { listOf(it.id, it.name, it.subtitle) } }
    return listOf(needsApp, error, notes, empty, loaded, noneOfItsOwn, frameworkLine, showFramework, said(groups), said(frameworkGroups))
}
