package example.coree2e

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.service.PluginService
import tserver.api.service.PluginServiceCall
import tserver.api.service.PluginServiceId

/** Runs inside the trusted official admin JAR and installs the initial core configuration. */
class CoreAdminCaller : ApplicationPlugin {
    private lateinit var service: PluginService
    private lateinit var target: CallbackTarget
    private val id = PluginServiceId("tserver-search-withdraw-core", 1)

    override fun onEnable(context: ApplicationPluginContext) {
        target = (context.io.targets.application() as CallbackTargetResult.Captured).target
        service = requireNotNull(context.services.find(id))
        val payload = record(
            "operationKey" to text("operation-configure-core-0001"),
            "config" to record(
                "ranks" to IoValue.Array(listOf(
                    rank("guest", 20, 1),
                    rank("veteran", 100, 0),
                )),
                "pendingCap" to text("1000"),
                "maxSpend" to text("0"),
                "startingCoins" to text("20"),
                "defaultSpend" to text("0"),
                "passwordIterations" to text("10000"),
            ),
        )
        val submission = service.request(PluginServiceCall(id, "core.configure", payload), target.sink { result ->
            val response = (result as? IoResult.Completed)?.value as? IoValue.Record
            val ok = (response?.values?.get("ok") as? IoValue.Bool)?.value == true
            if (ok) {
                System.setProperty("tserver.core.admin.done", "true")
            } else {
                val error = (response?.values?.get("error") as? IoValue.Text)?.value
                val detail = (response?.values?.get("detail") as? IoValue.Text)?.value
                System.setProperty("tserver.core.admin.error", "result=$result error=$error detail=$detail")
                System.setProperty("tserver.core.admin.done", "true")
            }
        })
        if (submission is IoSubmission.Rejected) {
            System.setProperty("tserver.core.admin.error", "submission=${submission.reason}")
            System.setProperty("tserver.core.admin.done", "true")
        }
    }

    private fun rank(name: String, capacity: Int, winsRequired: Int) = record(
        "name" to text(name),
        "capacity" to text(capacity.toString()),
        "winsRequired" to text(winsRequired.toString()),
    )

    private fun text(value: String) = IoValue.Text(value)
    private fun record(vararg fields: Pair<String, IoValue>) = IoValue.Record(linkedMapOf(*fields))
}
