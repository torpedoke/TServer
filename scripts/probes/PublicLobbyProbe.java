package example.probe;
import tserver.api.*;
import tserver.api.policy.*;
import tserver.api.room.*;
import java.nio.file.*;
import java.util.*;

/** Compiled only against published SDK; no runtime, game or headless imports. */
public final class PublicLobbyProbe implements Plugin {
  private PluginContext context;
  private PluginRoomAutomation automation;
  private PluginLobbyAutomation lobby;
  private Registration subscription, gate;
  private LobbyOperationId pending;
  private String spawnPolicy;
  private int step=0, ticks=0;
  private boolean failed=false, startSent=false, inMatchVerified=false;
  private final List<String> evidence=new ArrayList<>();
  public void onEnable(PluginContext c) {
    var settings=new Properties();
    try(var reader=Files.newBufferedReader(c.getDataDirectory().resolve("probe.properties"))) {
      settings.load(reader);
    } catch(java.io.IOException error){throw new java.io.UncheckedIOException(error);}
    require(PluginApiLevel.CURRENT == Integer.parseInt(settings.getProperty("api.level")),
            "SDK API level differs from the selected source/release baseline");
    spawnPolicy=settings.getProperty("spawn.policy");
    require(Set.of("empty","default","selective").contains(spawnPolicy),"invalid probe spawn policy");
    context=c; automation=c.getRoomAutomation(); lobby=automation.getLobbyAutomation();
    gate=c.getPolicies().registerLobbyActionGate("deny-nukes", facts -> {
      if (facts.getRequest() instanceof LobbyActionIntent.UpdateSettings) {
        var patch=((LobbyActionIntent.UpdateSettings)facts.getRequest()).getPatch();
        if(Boolean.TRUE.equals(patch.getNoNukes())) return new GateDecision.Deny(GateReason.POLICY);
      }
      return GateDecision.Allow.INSTANCE;
    });
    subscription=automation.subscribe(this::observe);
  }
  private void require(boolean b,String msg){if(!b)throw new IllegalStateException(msg);}
  private void record(String text){
    evidence.add(text);
    try { Files.writeString(context.getDataDirectory().resolve("trace.txt"),String.join("\n",evidence),java.nio.charset.StandardCharsets.UTF_8); }
    catch(Exception e){throw new RuntimeException(e);}
  }
  private LobbyOperationId submit(AutomationSnapshot s,LobbyState state,String key,List<LobbyChange> changes) {
    LobbyPlan plan=new LobbyPlan(state.getRevision(),changes);
    var result=lobby.submit(s,key,plan); require(result instanceof LobbyPlanSubmission.Accepted,"submit "+key+": "+result);
    var accepted=(LobbyPlanSubmission.Accepted)result;
    var duplicate=lobby.submit(s,key,plan); require(duplicate instanceof LobbyPlanSubmission.Accepted,"duplicate rejected");
    require(((LobbyPlanSubmission.Accepted)duplicate).getId().equals(accepted.getId()),"duplicate ID changed");
    require(((LobbyPlanSubmission.Accepted)duplicate).getDuplicate(),"not marked duplicate");
    record("accepted "+key+" id="+accepted.getId().getValue());return accepted.getId();
  }
  private String changes(LobbyPlanResult op) {
    return op.getChanges().stream().map(r -> r.getIndex()+":"+r.getStatus()+":"+r.getCode()+":members="+r.getAffectedMembers()).collect(java.util.stream.Collectors.joining(","));
  }
  private void observe(AutomationSnapshot s) {
    if(failed)return;
    try { advance(s); } catch(Throwable error) {
      failed=true;record("FAIL step="+step+" "+error);
      try {Files.writeString(context.getDataDirectory().resolve("FAIL.txt"),String.join("\n",evidence));}catch(Exception ignored){}
      throw error;
    }
  }
  private void advance(AutomationSnapshot s) {
    require(++ticks<1800,"probe timeout");
    if(s.getScope().getPhase()==RoomPhase.IN_MATCH) {
      var view=context.getRoomView().snapshot();
      if(!(view instanceof RoomViewResult.Available))return;
      var snapshot=((RoomViewResult.Available)view).getSnapshot();
      var roster=snapshot.getRoster();
      if(roster==null||roster.getState()==RosterState.COLLECTING)return;
      require(roster.getState()==RosterState.READY,"roster="+roster.getState()+" "+roster.getProblems());
      require(roster.getEntries().size()==2,"start roster size "+roster.getEntries().size());
      require(roster.getEntries().stream().allMatch(e->Boolean.TRUE.equals(e.getAi())),"not AI roster");
      if(!inMatchVerified) {
        verifyOptionalPublicCapabilities(snapshot);
        inMatchVerified=true;
        record("PASS MATCH_READY");
        try{Files.writeString(context.getDataDirectory().resolve("PASS.txt"),String.join("\n",evidence));}catch(Exception e){throw new RuntimeException(e);}
      }
      return;
    }
    require(s.getScope().getPhase()==RoomPhase.LOBBY,"unexpected phase");
    var stateResult=lobby.snapshot(s);require(stateResult instanceof LobbyStateResult.Available,"lobby snapshot="+stateResult);
    var state=((LobbyStateResult.Available)stateResult).getState();
    if(pending!=null) {
      var lookup=lobby.operation(pending); require(lookup instanceof LobbyPlanLookup.Available,"lost plan");
      var op=((LobbyPlanLookup.Available)lookup).getOperation();
      if(op.getStatus()==LobbyPlanStatus.PENDING||op.getStatus()==LobbyPlanStatus.RUNNING)return;
      if(step==5)require(op.getStatus()==LobbyPlanStatus.REJECTED,"gate did not reject "+op.getStatus());
      else require(op.getStatus()==LobbyPlanStatus.CONFIRMED,"operation "+pending+" "+op.getStatus()+" "+changes(op));
      record("executed step="+step+" status="+op.getStatus()+" results="+changes(op));pending=null;step++;
    }
    var ai=state.getMembers().stream().filter(m->Boolean.TRUE.equals(m.getAi())).toList();
    switch(step){
      case 0:
        // The first lobby observation can precede the worker's initial admission publication.
        if(!Files.exists(context.getDataDirectory().resolve("lobby-ready")))return;
        require(state.getSettings().getCapacity()!=null && state.getSettings().getCapacity()>=13,"configured engine capacity not published");
        var history=context.getEvents().matchHistory(0L,8,null);
        require(history instanceof tserver.api.match.MatchHistoryResult.Available,"production history unsupported "+history);
        require(((tserver.api.match.MatchHistoryResult.Available)history).getPage().getEntries().isEmpty(),"new session not empty");
        record("HISTORY_AVAILABLE_EMPTY; capacity="+state.getSettings().getCapacity()+"; maps="+(state.getCatalog()==null?-1:state.getCatalog().getMaps().size()));
        require(state.getSupportedOperations().containsAll(List.of(LobbyOperation.ADD_AI,LobbyOperation.REMOVE_AI,LobbyOperation.SWAP_PLAYERS,LobbyOperation.SET_FIXED_TEAMS)),"backend support incomplete");
        require(state.getCatalog()!=null&&!state.getCatalog().getMaps().isEmpty(),"real catalog unavailable");
        pending=submit(s,state,"add-one",List.of(LobbyChange.AddAi.INSTANCE));break;
      case 1:
        require(ai.size()==1,"first AI absent");pending=submit(s,state,"add-two",List.of(LobbyChange.AddAi.INSTANCE));break;
      case 2:
        require(ai.size()==2,"second AI absent");
        pending=submit(s,state,"rules",List.of(new LobbyChange.SettingsPatch(null,null,null,null,null,null,null,null,Boolean.FALSE,Boolean.FALSE,Boolean.TRUE, null, null, null)));break;
      case 3:
        pending=submit(s,state,"swap",List.of(new LobbyChange.SwapPlayers(ai.get(0).getRef(),ai.get(1).getRef())));break;
      case 4:
        pending=submit(s,state,"remove-one",List.of(new LobbyChange.RemoveAi(ai.get(0).getRef())));break;
      case 5:
        require(ai.size()==1,"AI removal absent");
        pending=submit(s,state,"denied-rule",List.of(new LobbyChange.SettingsPatch(null,null,null,null,null,null,Boolean.TRUE,null,null,null,null, null, null, null)));break;
      case 6:
        require(!Boolean.TRUE.equals(state.getSettings().getNoNukes()),"denied rule applied");
        pending=submit(s,state,"replacement",List.of(LobbyChange.AddAi.INSTANCE));break;
      case 7:
        require(ai.size()==2,"replacement absent");pending=submit(s,state,"teams",List.of(new LobbyChange.SetTeam(ai.get(0).getRef(),0),new LobbyChange.SetTeam(ai.get(1).getRef(),1)));break;
      case 8:
        var maps=state.getCatalog().getMaps();
        var selected=maps.stream().filter(m->m.getSelection().getType()==LobbyMapType.SKIRMISH && m.getSelection().getId().contains("[p2]")).findFirst().orElseThrow();
        record("MAP="+selected.getSelection().getId());
        pending=submit(s,state,"map",List.of(new LobbyChange.SettingsPatch(selected.getSelection(),null,null,null,null,null,null,null,null,null,null,null,null,null)));break;
      case 9:
        if(!startSent){ var result=automation.requestStart(s);require(result==RoomStartResult.ACCEPTED,"start rejected "+result);startSent=true;record("START_QUEUED"); }break;
    }
  }
  private void verifyOptionalPublicCapabilities(RoomViewSnapshot view) {
    var game=context.getGameplay();
    require(game.supportsTrackedSpawns(),"official final-guard spawn capability missing");
    var units=game.readUnits(new tserver.api.gameplay.UnitQuery(null,null,false,false,false,false,2048,null,null));
    require(units instanceof tserver.api.gameplay.UnitQueryResult.Available,"unit context unavailable "+units);
    var ctx=((tserver.api.gameplay.UnitQueryResult.Available)units).getSnapshot().getContext();
    require(view.getCurrentMatch()!=null && view.getRoster().getMatch().equals(view.getCurrentMatch()),"logical match reference mismatch");
    var participant=view.getRoster().getEntries().get(0);
    record("ROSTER_MATCH="+view.getCurrentMatch()+" participants="+view.getRoster().getEntries());
    var request=new tserver.api.gameplay.TrackedUnitSpawnRequest(ctx,participant.getParticipantId(),participant.getSlotAtStart(),"swDeployHelper",120.0,120.0);
    var first=game.spawnTracked("probe-spawn",request);
    require(first instanceof tserver.api.gameplay.TrackedSpawnSubmission.Recorded,"tracked spawn admission "+first);
    var operation=((tserver.api.gameplay.TrackedSpawnSubmission.Recorded)first).getOperation();
    var duplicate=game.spawnTracked("probe-spawn",request);
    require(duplicate instanceof tserver.api.gameplay.TrackedSpawnSubmission.Recorded,"duplicate rejected");
    require(((tserver.api.gameplay.TrackedSpawnSubmission.Recorded)duplicate).getOperation().getId().equals(operation.getId()),"duplicate spawn id changed");
    var lookup=game.spawnOperation(operation.getId());
    require(lookup instanceof tserver.api.gameplay.TrackedSpawnLookup.Found,"spawn lookup unavailable");
    var conflict=game.spawnTracked("probe-spawn",new tserver.api.gameplay.TrackedUnitSpawnRequest(ctx,participant.getParticipantId(),participant.getSlotAtStart(),"swDeployHelper",121.0,120.0));
    require(conflict instanceof tserver.api.gameplay.TrackedSpawnSubmission.Rejected && ((tserver.api.gameplay.TrackedSpawnSubmission.Rejected)conflict).getReason()==tserver.api.gameplay.TrackedSpawnFailure.KEY_CONFLICT,"spawn conflict unguarded");
    var ordinary=game.spawnUnit(participant.getSlotAtStart(),"swDeployHelper",130.0,120.0);
    if(spawnPolicy.equals("empty")) {
      require(operation.getOutcome() instanceof tserver.api.gameplay.TrackedSpawnOutcome.Rejected denied &&
              denied.getReason()==tserver.api.gameplay.UnitGameplayFailure.NOT_AUTHORIZED,"tracked empty allowlist "+operation.getOutcome());
      require(ordinary instanceof tserver.api.gameplay.UnitSpawnSubmission.Rejected denied &&
              denied.getReason()==tserver.api.gameplay.UnitGameplayFailure.NOT_AUTHORIZED,"ordinary empty allowlist "+ordinary);
    } else {
      require(operation.getOutcome() instanceof tserver.api.gameplay.TrackedSpawnOutcome.Queued,"tracked "+spawnPolicy+" "+operation.getOutcome());
      require(ordinary instanceof tserver.api.gameplay.UnitSpawnSubmission.Queued,"ordinary "+spawnPolicy+" "+ordinary);
    }
    var missing=game.spawnUnit(participant.getSlotAtStart(),"absentProbeUnit",130.0,120.0);
    var missingReason=spawnPolicy.equals("default") ? tserver.api.gameplay.UnitGameplayFailure.NOT_FOUND
                                               : tserver.api.gameplay.UnitGameplayFailure.NOT_AUTHORIZED;
    require(missing instanceof tserver.api.gameplay.UnitSpawnSubmission.Rejected denied &&
            denied.getReason()==missingReason,"unknown type under "+spawnPolicy+" "+missing);
    var wrong=game.spawnTracked("wrong-participant",new tserver.api.gameplay.TrackedUnitSpawnRequest(ctx,"unrelated-start-participant",participant.getSlotAtStart(),"swDeployHelper",120.0,120.0));
    require(wrong instanceof tserver.api.gameplay.TrackedSpawnSubmission.Recorded && ((tserver.api.gameplay.TrackedSpawnSubmission.Recorded)wrong).getOperation().getOutcome() instanceof tserver.api.gameplay.TrackedSpawnOutcome.Rejected && ((tserver.api.gameplay.TrackedSpawnOutcome.Rejected)((tserver.api.gameplay.TrackedSpawnSubmission.Recorded)wrong).getOperation().getOutcome()).getReason()==tserver.api.gameplay.UnitGameplayFailure.NOT_FOUND,"participant substitution not explicitly rejected "+wrong);
    record("SPAWN="+operation.getOutcome()+"; duplicateSameId=true; conflict=KEY_CONFLICT; wrongParticipant=REJECTED (Queued is not effect/client ACK)");
  }
  public void onDisable(){if(subscription!=null)subscription.close();if(gate!=null)gate.close();}
}
