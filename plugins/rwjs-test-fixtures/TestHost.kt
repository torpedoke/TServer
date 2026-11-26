package tserver.plugins.extraction.verification

import java.nio.file.Path
import java.util.logging.Logger
import tserver.api.*
import tserver.api.application.*
import tserver.api.io.*
import tserver.api.policy.*
import tserver.api.room.*
import tserver.api.schedule.*
import java.util.concurrent.CompletableFuture
import tserver.api.service.*
import tserver.api.web.*

class Targets : CallbackTargets() {
    private val target=issueTarget()
    override fun application()=CallbackTargetResult.Captured(target)
    override fun currentRoom()=application()
    override fun currentMatch()=application()
}
class Io : PluginIo {
    override val targets=Targets()
    var reject=false
    var hold=false
    var pending=mutableListOf<Pair<CompletionSink<IoResult>,IoWork>>()
    override fun submit(options: IoOptions,sink: CompletionSink<IoResult>,work: IoWork): IoSubmission {
        if(reject) return IoSubmission.Rejected(IoFailure.UNAVAILABLE)
        if(hold) pending+=sink to work else sink.handler.handle(IoResult.Completed(work.run(CancellationSignal { false })))
        return IoSubmission.Accepted(object : TaskTicket {
            override fun snapshot()=TaskSnapshot(1,TaskExecution.FINISHED,TaskDelivery.EXECUTED,false)
            override fun cancel()=false
        })
    }
    fun release() { val queued=pending.toList();pending.clear();queued.forEach { (sink,work)->sink.handler.handle(IoResult.Completed(work.run(CancellationSignal { false }))) } }
}
class Clock { var nanos=0L;fun advance(millis: Long) { nanos+=millis*1_000_000 } }
class Broker : PluginServiceRegistry {
    val handlers=linkedMapOf<PluginServiceId,PluginServiceHandler>()
    val calls=mutableListOf<PluginServiceCall>()
    var callerId="the-extraction-gameside"
    var hold=false
    var reject=false
    var resultOverride: IoResult?=null
    var lastSink: CompletionSink<IoResult>?=null
    override fun find(id: PluginServiceId): PluginService? {
        val handler=handlers[id] ?: return null
        return object : PluginService {
            override fun request(call: PluginServiceCall,sink: CompletionSink<IoResult>,options: IoOptions): IoSubmission {
                calls+=call;lastSink=sink
                if(reject) return IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
                if(!hold) {
                    val context=object : PluginServiceCallContext {
                        override val callerId=this@Broker.callerId
                        override val cancellation=CancellationSignal { false }
                        override fun complete(value: IoValue): Boolean { sink.handler.handle(resultOverride ?: IoResult.Completed(value));return true }
                        override fun fail(reason: IoFailure): Boolean { sink.handler.handle(IoResult.Failed(reason));return true }
                    }
                    handler.handle(call,context)
                }
                val ticket=object : TaskTicket {
                    override fun snapshot()=TaskSnapshot(1,TaskExecution.FINISHED,TaskDelivery.EXECUTED,false)
                    override fun cancel()=false
                }
                return IoSubmission.Accepted(ticket)
            }
        }
    }
    override fun publish(id: PluginServiceId,handler: PluginServiceHandler): Registration {
        check(id !in handlers);handlers[id]=handler
        return Registration { if(handlers[id] === handler) handlers.remove(id) }
    }
}
class Web : PluginWeb {
    val routes=linkedMapOf<Pair<WebMethod,String>,WebHandler>()
    val assets=linkedMapOf<String,String>()
    var failRegistration=false
    override fun register(route: WebRoute,handler: WebHandler): Registration {
        if(failRegistration) error("Web failure")
        routes[route.method to route.path]=handler
        return Registration { routes.remove(route.method to route.path) }
    }
    override fun assets(path: String,resourceRoot: String,access: WebAccess): Registration {
        assets[path]=resourceRoot
        return Registration { assets.remove(path) }
    }
}
class Scheduler : PluginScheduler {
    val callbacks=mutableListOf<ScheduledCallback>()
    var rejected=false
    override fun after(target: CallbackTarget,delayMillis: Long,callback: ScheduledCallback)=every(target,delayMillis,callback)
    override fun every(target: CallbackTarget,intervalMillis: Long,callback: ScheduledCallback): ScheduleSubmission {
        if(rejected) return ScheduleSubmission.Rejected(ScheduleFailure.QUEUE_FULL)
        callbacks+=callback
        return ScheduleSubmission.Accepted(object : ScheduledTicket {
            override fun snapshot()=ScheduledTaskSnapshot(1,ScheduledTaskState.SCHEDULED)
            override fun close() { callbacks.remove(callback) }
        })
    }
}
class Commands : PluginCommands {
    val handlers=mutableMapOf<String,PluginCommandHandler>()
    override fun register(command: PluginCommand,handler: PluginCommandHandler): Registration {
        handlers[command.name]=handler
        return Registration { handlers.remove(command.name) }
    }
}
class Policies : PluginPolicies by PluginPolicies.Unsupported {
    val gates=mutableMapOf<String,StartGatePolicy>()
    override fun registerStartGate(name: String,policy: StartGatePolicy): Registration {
        gates[name]=policy
        return Registration { gates.remove(name) }
    }
}
class RoomViews : PluginRoomView {
    val listeners=mutableListOf<RoomViewListener>()
    var current=RoomViewSnapshot(MessageScope("session","instance",1,RoomPhase.LOBBY),1,null,emptyList(),null,null)
    override fun snapshot()=RoomViewResult.Available(current)
    override fun subscribe(listener: RoomViewListener): Registration { listeners+=listener;return Registration { listeners.remove(listener) } }
    fun publish(snapshot: RoomViewSnapshot) { current=snapshot;listeners.toList().forEach { it.onChange(snapshot) } }
}
class Messages : PluginMessages {
    val sent=mutableListOf<Pair<MessageTarget,RoomMessage>>()
    var rejected=false
    override fun toPlayer(target: MessageTarget,message: RoomMessage): PluginMessageSubmission {
        if(rejected) return PluginMessageSubmission.Rejected(PluginMessageFailure.DENIED)
        sent+=target to message
        return PluginMessageSubmission.Accepted(1,CompletableFuture.completedFuture(PluginMessageReport(1,PluginMessageStatus.EMPTY,emptyList())))
    }
    override fun toRoom(message: RoomMessage)=PluginMessageSubmission.Rejected(PluginMessageFailure.DENIED)
}
class AppContext(val broker: Broker=Broker(),val webFixture: Web=Web(),private val supported: Boolean=true) : ApplicationPluginContext {
    override fun supports(capability: HostCapability)=supported && capability in setOf(HostCapability.SERVICES,HostCapability.WEB)
    override val services=broker
    override val web=webFixture
    override val pluginId="the-extraction-outside"
    override val dataDirectory=Path.of(System.getProperty("java.io.tmpdir"),"extraction-unused")
    override val logger=Logger.getAnonymousLogger()
}
class RoomContext(val broker: Broker=Broker(),val schedules: Scheduler=Scheduler(),val commandFixture: Commands=Commands(),val policyFixture: Policies=Policies(),
    val ioFixture: Io=Io(),val views: RoomViews=RoomViews(),val messageFixture: Messages=Messages(),private val supported: Boolean=true) : PluginContext {
    override fun supports(capability: HostCapability)=supported && capability in setOf(HostCapability.SERVICES,HostCapability.IO,HostCapability.SCHEDULER,HostCapability.COMMANDS,HostCapability.POLICIES,HostCapability.MESSAGES,HostCapability.ROOM_VIEW)
    override val services=broker
    override val io=ioFixture
    override val scheduler=schedules
    override val commands=commandFixture
    override val policies=policyFixture
    override val roomView=views
    override val messages=messageFixture
    override val dataDirectory=Path.of(System.getProperty("java.io.tmpdir"),"extraction-unused")
    override val logger=Logger.getAnonymousLogger()
}
