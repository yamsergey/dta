package io.yamsergey.dta.studio

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope

/** One project's context over the IDE's daemon connection (FR-001, FR-002). */
@Service(Service.Level.PROJECT)
class DtaProjectService(private val project: Project, scope: CoroutineScope) : Disposable {
    val context = ContextController(DtaApplicationService.get().session.state, scope, object : RememberedApp {
        private val kept get() = com.intellij.ide.util.PropertiesComponent.getInstance(project)
        override var app: String?
            get() = kept.getValue("dta.lastApp")
            set(value) = kept.setValue("dta.lastApp", value)
    })
    val injection = io.yamsergey.dta.studio.inject.InjectionWatcher(project, context, scope, this)
    val network = io.yamsergey.dta.studio.network.NetworkController(context, scope)
    val layout = io.yamsergey.dta.studio.layout.LayoutController(context, scope, io.yamsergey.dta.studio.layout.LayoutSettings.get(project))
    /** The app's layout selection shared with agents (feature 055). */
    val selection = io.yamsergey.dta.studio.layout.SharedSelection(context, scope)
    /** The app's timeline (feature 017). */
    val timeline = io.yamsergey.dta.studio.timeline.TimelineController(context, scope, enabled = io.yamsergey.dta.studio.inject.InjectionSettings.get().timeline)
    /** The app's protobuf schemas and mappings from this project (feature 013). */
    val schemaSync = io.yamsergey.dta.studio.schemas.SchemaSync(project, context, scope, this)
    val scope: CoroutineScope = scope

    init {
        DtaApplicationService.get().ensureStarted()
        injection.refresh()
    }

    override fun dispose() = Unit

    companion object {
        fun get(project: Project): DtaProjectService = project.getService(DtaProjectService::class.java)
    }
}
