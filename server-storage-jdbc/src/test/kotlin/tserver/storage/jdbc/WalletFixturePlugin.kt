package tserver.storage.jdbc

import tserver.api.application.*
import tserver.api.io.*
import tserver.api.storage.*

/** 进入独立 JAR；不依赖 runtime/JDBC，验证公共 SDK 足够完成一次事务。 */
class WalletFixturePlugin : ApplicationPlugin {
    override fun onEnable(context: ApplicationPluginContext) {
        val target = (context.io.targets.application() as CallbackTargetResult.Captured).target
        val submission = context.storage.write(MutationKey("fixture-write"), listOf(SqlCommand(
            "INSERT INTO wallet(id,coins) VALUES(?,?)", listOf(SqlValue.Integer(1), SqlValue.Integer(12)))),
            target.sink { result -> System.setProperty("tserver.test.storage.fixture", result.state.name) })
        check(submission is IoSubmission.Accepted)
    }
}
