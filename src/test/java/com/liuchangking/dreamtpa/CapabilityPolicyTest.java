package com.liuchangking.dreamtpa;

import com.liuchangking.dreamengine.api.server.ServerPresence;
import com.liuchangking.dreamtpa.request.RequestBinding;
import com.liuchangking.dreamtpa.transport.TpaPacket;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CapabilityPolicyTest {
    final long now = 1_000_000;
    final UUID a = UUID.randomUUID(), b = UUID.randomUUID(), sa = UUID.randomUUID(), sb = UUID.randomUUID();
    RequestBinding request() { return new RequestBinding(UUID.randomUUID(), a, "甲", b, "乙", "a", "b", sa, sb, now, now+120000); }
    ServerPresence presence(String server, UUID session, Map<UUID,String> players) {
        return new ServerPresence(server, true, UUID.randomUUID(), session == null ? Map.of() : Map.of(DreamTPA.CAPABILITY, new ServerPresence.Capability(2,session)), players);
    }
    Map<String,ServerPresence> ready() { return Map.of("a", presence("a",sa,Map.of(a,"甲")), "b",presence("b",sb,Map.of(b,"乙"))); }
    @Test void happyPathAndExpiry() { assertTrue(DreamTPA.bindingMatches(request(),ready(),now)); assertFalse(DreamTPA.bindingMatches(request(),ready(),now+120000)); }
    @Test void absentCapabilityBlocksEvenWhenPlayerAndGroupArePresent() {
        var map = new HashMap<>(ready()); map.put("b",presence("b",null,Map.of(b,"乙")));
        assertFalse(DreamTPA.bindingMatches(request(),map,now));
    }
    @Test void restartOrReenableSessionCannotAcceptOldRequest() {
        var map = new HashMap<>(ready()); map.put("b",presence("b",UUID.randomUUID(),Map.of(b,"乙")));
        assertFalse(DreamTPA.bindingMatches(request(),map,now));
    }
    @Test void movingToBattlefieldOrDuplicatePresenceNeverFollowsPlayer() {
        var map = new HashMap<>(ready()); map.put("battle",presence("battle",null,Map.of(b,"乙")));
        assertFalse(DreamTPA.bindingMatches(request(),map,now));
        map.put("b",presence("b",sb,Map.of())); assertFalse(DreamTPA.bindingMatches(request(),map,now));
    }
    @Test void missingSourceOfflineAndWrongProtocolBlock() {
        var map = new HashMap<>(ready()); map.remove("a"); assertFalse(DreamTPA.bindingMatches(request(),map,now));
        map = new HashMap<>(ready()); map.put("a",new ServerPresence("a",false,UUID.randomUUID(),Map.of(),Map.of()));
        assertFalse(DreamTPA.bindingMatches(request(),map,now));
        map = new HashMap<>(ready()); map.put("b",new ServerPresence("b",true,UUID.randomUUID(),Map.of(DreamTPA.CAPABILITY,new ServerPresence.Capability(1,sb)),Map.of(b,"乙")));
        assertFalse(DreamTPA.bindingMatches(request(),map,now));
    }
    @Test void wireValidatesVersionDirectionAndLifetime() {
        var b=request();
        assertTrue(new TpaPacket(2,TpaPacket.Kind.REQUEST,"a",b).valid(now));
        assertFalse(new TpaPacket(1,TpaPacket.Kind.REQUEST,"a",b).valid(now));
        assertFalse(new TpaPacket(2,TpaPacket.Kind.ACCEPT,"a",b).valid(now));
        assertFalse(new TpaPacket(2,TpaPacket.Kind.CANCEL,"foreign",b).valid(now));
        assertEquals("a",new TpaPacket(2,TpaPacket.Kind.ACCEPT,"b",b).receiver());
        assertFalse(new TpaPacket(2,TpaPacket.Kind.REQUEST,"a",b).valid(now+120000));
    }
}
