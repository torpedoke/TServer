package example.coree2e

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.service.PluginService
import tserver.api.service.PluginServiceCall
import tserver.api.service.PluginServiceId

/** Runs inside a separately loaded importer JAR; observations cross the loader as strings. */
class CoreSettlementCaller : Plugin {
    private lateinit var service: PluginService
    private lateinit var target: CallbackTarget
    private val id = PluginServiceId("tserver-search-withdraw-core", 1)

    override fun onEnable(context: PluginContext) {
        target = (context.io.targets.currentRoom() as CallbackTargetResult.Captured).target
        service = requireNotNull(context.services.find(id))
        next(0)
    }

    private fun next(index: Int) {
        if (index == 7) {
            System.setProperty("tserver.core.e2e.done", "true")
            return
        }
        val method = listOf("account.ensure", "account.ensure", "settlement.prepare",
            "settlement.prepare", "settlement.settle", "settlement.settle", "settlement.recoverAttempt")[index]
        val payload = when (index) {
            0, 1 -> account(if (index == 0) "a" else "b")
            2, 3 -> record("matchKey" to text("match-1"), "ruleVersion" to text("1"),
                "members" to IoValue.Array(listOf(member("a", 0, true, 7), member("b", 1, false, 11))))
            else -> record("matchKey" to text("match-1"), "attemptNo" to text("1"))
        }
        val submission = service.request(PluginServiceCall(id, method, payload), target.sink { result ->
            val response = (result as? IoResult.Completed)?.value as? IoValue.Record
            val ok = (response?.values?.get("ok") as? IoValue.Bool)?.value == true
            if (!ok) {
                val error = (response?.values?.get("error") as? IoValue.Text)?.value
                val detail = (response?.values?.get("detail") as? IoValue.Text)?.value
                System.setProperty("tserver.core.e2e.error", "step=$index method=$method result=$result error=$error detail=$detail")
                System.setProperty("tserver.core.e2e.done", "true")
            } else {
                val value = response.values["value"] as IoValue.Record
                val disposition = (value.values["disposition"] as? IoValue.Text)?.value ?: "OK"
                System.setProperty("tserver.core.e2e.step.$index", disposition)
                next(index + 1)
            }
        })
        if (submission is IoSubmission.Rejected) {
            System.setProperty("tserver.core.e2e.error", "step=$index method=$method submission=${submission.reason}")
            System.setProperty("tserver.core.e2e.done", "true")
        }
    }

    private fun account(name: String) = record(
        "operationKey" to text("operation-ensure-$name-0001"),
        "accountId" to text(name), "identityKey" to text("identity-$name"), "alias" to text("alias_$name"),
        "displayName" to text(name), "credentialSalt" to IoValue.Bytes(byteArrayOf()),
        "credentialHash" to IoValue.Bytes(byteArrayOf()), "credentialIterations" to text("0"),
        "rankIndex" to text("0"), "startingCoins" to text("20"), "matchSpend" to text("0"),
    )

    private fun member(name: String, slot: Int, won: Boolean, reward: Int) = record(
        "participantId" to text("participant-$name"), "accountId" to text(name), "slot" to text(slot.toString()),
        "won" to IoValue.Bool(won), "mineKey" to text("mine-$name"), "reward" to text(reward.toString()),
    )

    private fun text(value: String) = IoValue.Text(value)
    private fun record(vararg fields: Pair<String, IoValue>) = IoValue.Record(linkedMapOf(*fields))
}
