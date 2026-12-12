package com.liuchangking.dreamtpa;

import com.liuchangking.dreamengine.api.DreamServerAPI;
import com.liuchangking.dreamengine.api.server.ServerCapabilityAPI;
import com.liuchangking.dreamengine.api.server.ServerPresence;
import com.liuchangking.dreamengine.utils.MessageUtil;
import com.liuchangking.dreamtpa.request.RequestBinding;
import com.liuchangking.dreamtpa.transport.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.*;
import org.mockito.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DreamTPAFlowTest {
    DreamTPA plugin;
    Player sender, local;
    UUID senderId=UUID.randomUUID(), targetId=UUID.randomUUID(), sourceSession=UUID.randomUUID(), targetSession=UUID.randomUUID();
    Map<String,ServerPresence> directory;
    List<TpaPacket> published;
    Map<UUID,Player> players;
    MockedStatic<Bukkit> bukkit;
    MockedStatic<DreamServerAPI> servers;
    MockedStatic<ServerCapabilityAPI> capabilities;
    MockedStatic<MessageUtil> messages;
    World world;

    @BeforeEach void setup() throws Exception {
        bukkit=mockStatic(Bukkit.class); servers=mockStatic(DreamServerAPI.class);
        capabilities=mockStatic(ServerCapabilityAPI.class); messages=mockStatic(MessageUtil.class);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
        servers.when(DreamServerAPI::getServerId).thenReturn("a");
        servers.when(DreamServerAPI::getGroupsOfCurrentServer).thenReturn(List.of("mxsc"));
        servers.when(()->DreamServerAPI.getServersByGroup("mxsc")).thenReturn(List.of("a","b","battle"));
        capabilities.when(()->ServerCapabilityAPI.localSession(DreamTPA.CAPABILITY,2)).thenReturn(sourceSession);
        world=mock(World.class); sender=player(senderId,"甲"); local=player(UUID.randomUUID(),"同服乙");
        players=new HashMap<>(); players.put(senderId,sender);
        bukkit.when(()->Bukkit.getPlayer(any(UUID.class))).thenAnswer(i->players.get(i.getArgument(0)));
        bukkit.when(()->Bukkit.getPlayerExact(anyString())).thenAnswer(i->players.values().stream().filter(p->p.getName().equals(i.getArgument(0))).findFirst().orElse(null));
        bukkit.when(Bukkit::getOnlinePlayers).thenAnswer(i->List.copyOf(players.values()));
        plugin=mock(DreamTPA.class,CALLS_REAL_METHODS); when(plugin.isEnabled()).thenReturn(true);
        for(Field f:DreamTPA.class.getDeclaredFields()) if(f.getType()==Map.class) {f.setAccessible(true);f.set(plugin,new ConcurrentHashMap<>());}
        set("active",true);set("crossServerMode",true);set("expireSeconds",120);set("capabilitySession",sourceSession);
        TpaTransport transport=mock(TpaTransport.class);when(transport.connected()).thenReturn(true);set("transport",transport);
        published=new ArrayList<>();when(transport.publish(any())).thenAnswer(i->{published.add(i.getArgument(0));return CompletableFuture.completedFuture(true);});
        plugin.playerJoined(sender);
        directory=new HashMap<>();directory.put("a",presence("a",sourceSession,Map.of(senderId,"甲")));
        directory.put("b",presence("b",targetSession,Map.of(targetId,"远端乙")));
        directory.put("battle",presence("battle",null,Map.of()));
        capabilities.when(()->ServerCapabilityAPI.queryAsync(any())).thenAnswer(i->CompletableFuture.completedFuture(Map.copyOf(directory)));
        servers.when(()->DreamServerAPI.sendPlayerToServer(sender,"b")).thenReturn(true);
    }
    @AfterEach void close() { messages.close(); capabilities.close(); servers.close(); bukkit.close(); }
    Player player(UUID id,String name) {Player p=mock(Player.class);when(p.getUniqueId()).thenReturn(id);when(p.getName()).thenReturn(name);when(p.isOnline()).thenReturn(true);when(p.getLocation()).thenReturn(new Location(world,1,70,1));return p;}
    ServerPresence presence(String sid,UUID session,Map<UUID,String> names) {return new ServerPresence(sid,true,UUID.randomUUID(),session==null?Map.of():Map.of(DreamTPA.CAPABILITY,new ServerPresence.Capability(2,session)),names);}
    void set(String name,Object value)throws Exception {Field f=DreamTPA.class.getDeclaredField(name);f.setAccessible(true);f.set(plugin,value);}
    Object field(String name)throws Exception {Field f=DreamTPA.class.getDeclaredField(name);f.setAccessible(true);return f.get(plugin);}
    void receive(TpaPacket.Kind kind,RequestBinding binding)throws Exception {Method m=DreamTPA.class.getDeclaredMethod("receive",TpaPacket.class);m.setAccessible(true);m.invoke(plugin,new TpaPacket(2,kind,"b",binding));}
    RequestBinding request() {assertTrue(plugin.sendRequest(sender,"远端乙"));return published.get(0).request();}

    @Test void remoteSwitchRequiresAcknowledgementCommitAndReadyAndConsumesDuplicate()throws Exception {
        RequestBinding b=request();assertEquals(TpaPacket.Kind.REQUEST,published.get(0).kind());
        servers.verify(()->DreamServerAPI.sendPlayerToServer(any(),anyString()),never());
        receive(TpaPacket.Kind.RECEIVED,b);receive(TpaPacket.Kind.ACCEPT,b);
        assertEquals(TpaPacket.Kind.COMMIT,published.get(1).kind());
        servers.verify(()->DreamServerAPI.sendPlayerToServer(any(),anyString()),never());
        receive(TpaPacket.Kind.READY,b);receive(TpaPacket.Kind.READY,b);
        servers.verify(()->DreamServerAPI.sendPlayerToServer(sender,"b"),times(1));
        plugin.playerQuit(sender);assertNotNull(plugin.getRequestByRequester(senderId));
        receive(TpaPacket.Kind.ARRIVED,b);assertNull(plugin.getRequestByRequester(senderId));
    }
    @Test void installingNoPluginBlocksManualNameAndUuidEvenWithinGroup() {
        directory.put("b",presence("b",null,Map.of(targetId,"远端乙")));
        assertTrue(plugin.sendRequest(sender,"远端乙"));assertTrue(plugin.sendRequest(sender,targetId.toString()));
        assertTrue(published.isEmpty());assertNull(plugin.getRequestByRequester(senderId));
    }
    @Test void targetEnteringBattlefieldAfterRequestCancelsInsteadOfFollowing()throws Exception {
        RequestBinding b=request();receive(TpaPacket.Kind.RECEIVED,b);
        directory.put("b",presence("b",targetSession,Map.of()));directory.put("battle",presence("battle",null,Map.of(targetId,"远端乙")));
        receive(TpaPacket.Kind.ACCEPT,b);
        assertNull(plugin.getRequestByRequester(senderId));assertEquals(TpaPacket.Kind.CANCEL,published.get(1).kind());
        servers.verify(()->DreamServerAPI.sendPlayerToServer(any(),anyString()),never());
    }
    @Test void quitBeforeReadyCancelsAndStaleAcceptanceCannotReviveRequest()throws Exception {
        RequestBinding b=request();plugin.playerQuit(sender);receive(TpaPacket.Kind.ACCEPT,b);receive(TpaPacket.Kind.READY,b);
        assertNull(plugin.getRequestByRequester(senderId));servers.verify(()->DreamServerAPI.sendPlayerToServer(any(),anyString()),never());
    }
    @Test void tabUsesOnlyMemoryAndExcludesUnsupportedServers()throws Exception {
        directory.put("battle",presence("battle",null,Map.of(UUID.randomUUID(),"战场玩家")));
        set("directory",Map.copyOf(directory));set("directoryAt",System.currentTimeMillis());
        assertEquals(List.of("远端乙"),plugin.getAvailablePlayerNames(sender));
        capabilities.verify(()->ServerCapabilityAPI.queryAsync(any()),never());
        servers.verify(DreamServerAPI::getClusterPlayers,never());
    }
    @Test void localAcceptAndDenyWorkWithoutRedisOrCrossServerMode()throws Exception {
        set("crossServerMode",false);set("capabilitySession",null);players.put(local.getUniqueId(),local);plugin.playerJoined(local);
        when(sender.teleport(any(Location.class))).thenReturn(true);
        assertTrue(plugin.sendRequest(sender,local.getName()));assertTrue(plugin.acceptRequest(local,senderId.toString()));
        verify(sender).teleport(any(Location.class));assertFalse(plugin.acceptRequest(local,null));
        assertTrue(plugin.sendRequest(sender,local.getName()));assertTrue(plugin.denyRequest(local,null));
        capabilities.verify(()->ServerCapabilityAPI.queryAsync(any()),never());
    }
    @Test void staleGuiRequestIdCannotAcceptReplacement() {
        players.put(local.getUniqueId(),local);plugin.playerJoined(local);plugin.sendRequest(sender,local.getName());
        String old=plugin.getRequestByRequester(senderId).getRequestId().toString();plugin.sendRequest(sender,local.getName());
        assertFalse(plugin.acceptRequest(local,old));verify(sender,never()).teleport(any(Location.class));
    }
    @Test void newRuntimeAtTargetInvalidatesAcceptedRequest()throws Exception {
        RequestBinding b=request();receive(TpaPacket.Kind.RECEIVED,b);receive(TpaPacket.Kind.ACCEPT,b);
        directory.put("b",presence("b",UUID.randomUUID(),Map.of(targetId,"远端乙")));receive(TpaPacket.Kind.READY,b);
        servers.verify(()->DreamServerAPI.sendPlayerToServer(any(),anyString()),never());assertNull(plugin.getRequestByRequester(senderId));
    }
    @Test void deniedStpPermissionPreventsRequest() {
        Gate gate=mock(Gate.class);when(gate.isEnabled()).thenReturn(true);when(gate.canPlayerAccessServer(any(),anyString())).thenReturn(false);
        PluginManager manager=mock(PluginManager.class);when(manager.getPlugin("STP")).thenReturn(gate);bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
        plugin.sendRequest(sender,"远端乙");assertTrue(published.isEmpty());
    }
    void packet(TpaPacket p)throws Exception {Method m=DreamTPA.class.getDeclaredMethod("receive",TpaPacket.class);m.setAccessible(true);m.invoke(plugin,p);}
    RequestBinding preparedReceiver()throws Exception {
        long now=System.currentTimeMillis();
        RequestBinding b=new RequestBinding(UUID.randomUUID(),senderId,"甲",targetId,"远端乙","a","b",sourceSession,targetSession,now,now+120000);
        servers.when(DreamServerAPI::getServerId).thenReturn("b");set("capabilitySession",targetSession);
        capabilities.when(()->ServerCapabilityAPI.localSession(DreamTPA.CAPABILITY,2)).thenReturn(targetSession);
        players.clear();Player receiver=player(targetId,"远端乙");players.put(targetId,receiver);plugin.playerJoined(receiver);
        packet(new TpaPacket(2,TpaPacket.Kind.REQUEST,"a",b));
        assertEquals(TpaPacket.Kind.RECEIVED,published.get(0).kind());
        assertTrue(plugin.acceptRequest(receiver,b.id().toString()));assertEquals(TpaPacket.Kind.ACCEPT,published.get(1).kind());
        packet(new TpaPacket(2,TpaPacket.Kind.COMMIT,"a",b));
        assertEquals(TpaPacket.Kind.READY,published.get(2).kind());return b;
    }
    @Test void receiverUsesOneTicketAndAcknowledgesOnlyAfterSuccessfulLanding()throws Exception {
        preparedReceiver();Location arrival=plugin.consumeArrival(senderId);assertNotNull(arrival);assertNull(plugin.consumeArrival(senderId));
        assertFalse(plugin.wasFastConsumed(senderId));assertEquals(3,published.size());
        plugin.completeArrival(senderId,true);assertTrue(plugin.wasFastConsumed(senderId));
        assertEquals(TpaPacket.Kind.ARRIVED,published.get(3).kind());plugin.completeArrival(senderId,true);assertEquals(4,published.size());
    }
    @Test void failedLandingNeverSendsArrivedAndCannotReuseTicket()throws Exception {
        preparedReceiver();assertNotNull(plugin.consumeArrival(senderId));plugin.completeArrival(senderId,false);
        assertFalse(plugin.wasFastConsumed(senderId));assertNull(plugin.consumeArrival(senderId));
        assertTrue(published.stream().noneMatch(p->p.kind()==TpaPacket.Kind.ARRIVED));
    }
    @Test void targetQuitRemovesPreparedLandingTicket()throws Exception {
        preparedReceiver();plugin.playerQuit(players.get(targetId));assertNull(plugin.consumeArrival(senderId));
    }
    @Test void revokedCapabilityRejectsLandingTicket()throws Exception {
        preparedReceiver();set("capabilitySession",null);assertNull(plugin.consumeArrival(senderId));
    }
    @Test void cancellationBeforeLateRequestPreventsResurrection()throws Exception {
        RequestBinding b=preparedReceiver();packet(new TpaPacket(2,TpaPacket.Kind.CANCEL,"a",b));
        packet(new TpaPacket(2,TpaPacket.Kind.REQUEST,"a",b));assertTrue(plugin.getRemoteRequests(targetId).isEmpty());
        assertNull(plugin.consumeArrival(senderId));
    }
    public interface Gate extends org.bukkit.plugin.Plugin {boolean canPlayerAccessServer(Player p,String s);String getServerNoPermissionMessage(String s);}
}
