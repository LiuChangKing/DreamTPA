package com.liuchangking.dreamtpa;

import com.liuchangking.dreamengine.api.DreamServerAPI;
import com.liuchangking.dreamengine.api.MysqlConfigAPI;
import com.liuchangking.dreamengine.api.server.ServerCapabilityAPI;
import com.liuchangking.dreamengine.api.server.ServerPresence;
import com.liuchangking.dreamengine.mysqlconfig.MysqlConfigStore;
import com.liuchangking.dreamengine.utils.MessageUtil;
import com.liuchangking.dreamtpa.command.*;
import com.liuchangking.dreamtpa.gui.TpaGui;
import com.liuchangking.dreamtpa.listener.*;
import com.liuchangking.dreamtpa.request.*;
import com.liuchangking.dreamtpa.transport.*;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Explicit, versioned readiness is required for every remote request. */
public final class DreamTPA extends JavaPlugin {
    public static final String CAPABILITY = "dreamtpa.cross-server";
    public static final int PROTOCOL = 2;
    private static final long TRANSFER_TTL = 10_000L;
    private final Map<UUID, TeleportRequest> outgoing = new LinkedHashMap<>();
    private final Map<UUID, Incoming> incoming = new LinkedHashMap<>();
    private final Map<UUID, Stage> stages = new HashMap<>();
    private final Map<UUID, Long> deadlines = new HashMap<>(), tombstones = new HashMap<>();
    private final Map<UUID, Arrival> arrivals = new ConcurrentHashMap<>();
    private final Map<UUID, Arrival> claimedArrivals = new ConcurrentHashMap<>();
    private final Map<UUID, Long> fastConsumed = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> playerSessions = new ConcurrentHashMap<>(), resolving = new HashMap<>();
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Map<String, ServerPresence> directory = Map.of();
    private volatile long directoryAt;
    private volatile UUID capabilitySession;
    private volatile boolean active;
    private int expireSeconds;
    private boolean crossServerMode;
    private TpaTransport transport;
    private TpaGui gui;
    private MysqlConfigStore configStore;
    private enum Stage { SENT, RECEIVED, COMMITTING, VALIDATING_SWITCH, SWITCHING }
    private static final class Incoming {
        final RequestBinding binding;
        final UUID targetConnection;
        Location location;
        long deadline;
        boolean accepting, committed;
        Incoming(RequestBinding b, UUID connection) { binding = b; targetConnection = connection; }
    }
    private record Arrival(RequestBinding binding, UUID targetConnection, Location location, long expiresAt) { }
    private record Target(UUID uuid, String name, String server, UUID session) { }

    @Override public void onEnable() {
        loadMysqlConfig(); active = true; gui = new TpaGui(this);
        Bukkit.getOnlinePlayers().forEach(this::playerJoined);
        TpaCommand tpa = new TpaCommand(this);
        getCommand("dreamtpa").setExecutor(tpa); getCommand("dreamtpa").setTabCompleter(tpa);
        TpAcceptCommand accept = new TpAcceptCommand(this);
        getCommand("tpaccept").setExecutor(accept); getCommand("tpaccept").setTabCompleter(accept);
        TpDenyCommand deny = new TpDenyCommand(this);
        getCommand("tpdeny").setExecutor(deny); getCommand("tpdeny").setTabCompleter(deny);
        Bukkit.getPluginManager().registerEvents(new RequestListener(this), this);
        Bukkit.getPluginManager().registerEvents(new TeleportListener(this), this);
        Bukkit.getPluginManager().registerEvents(gui, this);
        if (crossServerMode) {
            PaperTeleportListener.register(this);
            transport = new TpaTransport(p -> main(() -> receive(p)), c -> main(() -> connectionChanged(c)));
            transport.start();
        }
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        getLogger().info("DreamTPA capability protocol v2; cross-server=" + crossServerMode);
    }
    @Override public void onDisable() {
        active = false; withdraw();
        if (transport != null) transport.close();
        outgoing.clear(); incoming.clear(); arrivals.clear(); claimedArrivals.clear(); stages.clear(); deadlines.clear();
        tombstones.clear(); playerSessions.clear(); resolving.clear(); fastConsumed.clear(); directory = Map.of();
    }
    private void loadMysqlConfig() {
        if (configStore == null) configStore = MysqlConfigAPI.createStore(this, "dreamtpa_config", Set.of("config.yml"));
        configStore.init(); configStore.reload("config.yml");
        YamlConfiguration config = configStore.getYaml("config.yml");
        int expiry = config.getInt("request-expire-seconds", 120);
        if (expiry < 5 || expiry > 600) throw new IllegalArgumentException("request-expire-seconds 必须为 5–600 秒");
        boolean mode = config.getBoolean("cross-server-mode", true);
        if (active && mode != crossServerMode) throw new IllegalArgumentException("跨服模式变更需要重启；运行配置未改变");
        expireSeconds = expiry; crossServerMode = mode;
    }
    public void reloadMysqlConfig() { loadMysqlConfig(); invalidateRemote("配置已重载，请重新申请"); withdraw(); updateReadiness(); }
    public boolean isCrossServerMode() { return crossServerMode; }
    public int getExpireSeconds() { return expireSeconds; }
    public TpaGui getGui() { return gui; }
    private String server() { return DreamServerAPI.getServerId(); }
    private boolean ready() {
        return active && crossServerMode && transport != null && transport.connected() && capabilitySession != null
                && capabilitySession.equals(ServerCapabilityAPI.localSession(CAPABILITY, PROTOCOL));
    }
    private void withdraw() {
        UUID old = capabilitySession; capabilitySession = null;
        if (old != null) ServerCapabilityAPI.unregister(this, CAPABILITY, old);
    }
    private void connectionChanged(boolean connected) {
        if (!connected) { withdraw(); invalidateRemote("跨服连接中断，请稍后重新申请"); }
        else updateReadiness();
    }
    private void updateReadiness() {
        if (active && crossServerMode && transport != null && transport.connected()
                && server() != null && !server().isBlank() && capabilitySession == null) {
            capabilitySession = ServerCapabilityAPI.register(this, CAPABILITY, PROTOCOL);
            getLogger().info("跨服 TPA 能力已登记: " + server());
        }
    }
    private Set<String> scope() {
        Set<String> ids = new LinkedHashSet<>();
        for (String group : DreamServerAPI.getGroupsOfCurrentServer()) ids.addAll(DreamServerAPI.getServersByGroup(group));
        if (server() != null) ids.add(server());
        return Set.copyOf(ids);
    }
    private void inspect(Consumer<Map<String, ServerPresence>> ok, Runnable failed) {
        if (!ready()) { failed.run(); return; }
        UUID expected = capabilitySession;
        ServerCapabilityAPI.queryAsync(scope()).whenComplete((values, error) -> main(() -> {
            if (error != null || !ready() || !Objects.equals(expected, capabilitySession)) failed.run();
            else ok.accept(values);
        }));
    }
    private void refreshDirectory() {
        if (!ready()) { directory = Map.of(); return; }
        if (!refreshing.compareAndSet(false, true)) return;
        inspect(v -> { directory = v; directoryAt = System.currentTimeMillis(); refreshing.set(false); },
                () -> { directory = Map.of(); refreshing.set(false); });
    }
    public List<String> getAvailablePlayerNames(Player viewer) {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Bukkit.getOnlinePlayers().forEach(p -> names.add(p.getName()));
        if (ready() && System.currentTimeMillis() - directoryAt < 5000)
            directory.values().stream().filter(p -> p.capability(CAPABILITY, PROTOCOL) != null).forEach(p -> names.addAll(p.players().values()));
        names.remove(viewer.getName()); return List.copyOf(names);
    }
    public boolean sendRequest(Player requester, String input) {
        if (!active || !requester.isOnline() || input == null || input.isBlank()) return false;
        Player local = findLocal(input);
        if (local != null) return createLocal(requester, local);
        if (!crossServerMode) { error(requester, "玩家不在线", "该玩家不在当前服务器"); return false; }
        if (!ready()) { error(requester, "暂时无法申请", "跨服传送服务尚未就绪"); return false; }
        UUID attempt = UUID.randomUUID(), connection = playerSessions.get(requester.getUniqueId());
        Location origin = requester.getLocation().clone(); resolving.put(requester.getUniqueId(), attempt);
        inspect(values -> {
            if (!resolving.remove(requester.getUniqueId(), attempt) || !connected(requester, connection) || moved(origin, requester.getLocation())) return;
            List<Target> matches = new ArrayList<>();
            for (ServerPresence p : values.values()) for (var entry : p.players().entrySet()) {
                if (entry.getValue().equalsIgnoreCase(input) || entry.getKey().toString().equalsIgnoreCase(input)) {
                    var cap = p.capability(CAPABILITY, PROTOCOL);
                    matches.add(new Target(entry.getKey(), entry.getValue(), p.serverId(), cap == null ? null : cap.session()));
                }
            }
            if (matches.size() != 1) { error(requester, "暂时无法申请", matches.isEmpty() ? "该玩家不在线或不在当前群组" : "玩家正在切服，请稍后重试"); return; }
            Target target = matches.get(0);
            if (target.session == null) {
                error(requester, "无法申请", values.get(target.server).bootId() == null ? "对方服务器状态尚未确认，请稍后重试" : "对方所在服务器不支持跨服传送请求"); return;
            }
            if (target.server.equals(server()) || target.uuid.equals(requester.getUniqueId())) { error(requester, "无法申请", "玩家状态已变化，请重新申请"); return; }
            if (!canAccessStpServer(requester, target.server)) { error(requester, "无法申请", stpNoPermissionMessage(target.server)); return; }
            cancelPrevious(requester);
            TeleportRequest request = new TeleportRequest(requester, target.uuid, target.name, target.server, expireSeconds);
            long now = System.currentTimeMillis();
            RequestBinding b = new RequestBinding(request.getRequestId(), requester.getUniqueId(), requester.getName(), target.uuid, target.name,
                    server(), target.server, capabilitySession, target.session, now, now + expireSeconds * 1000L);
            request.setBinding(b); outgoing.put(requester.getUniqueId(), request); stages.put(b.id(), Stage.SENT); deadlines.put(b.id(), now + 5000);
            publish(TpaPacket.Kind.REQUEST, b, () -> cancel(request, "请求未能送达，请稍后重试"));
        }, () -> { if (resolving.remove(requester.getUniqueId(), attempt)) error(requester, "暂时无法申请", "无法确认服务器状态，请稍后重试"); });
        return true; // GUI closes; success is displayed only after receiver acknowledgement.
    }
    private boolean createLocal(Player requester, Player target) {
        if (requester.getUniqueId().equals(target.getUniqueId())) { error(requester, "无法申请", "你不能向自己发送传送请求"); return false; }
        cancelPrevious(requester);
        TeleportRequest request = new TeleportRequest(requester, target.getUniqueId(), target.getName(), server(), expireSeconds);
        outgoing.put(requester.getUniqueId(), request); refreshInboxIfViewing(target.getUniqueId());
        MessageUtil.notifySuccess(requester, "请求已发送", "已向 " + target.getName() + " 发送传送请求");
        notifyIncoming(target, requester.getName()); return true;
    }
    private Player findLocal(String input) {
        Player p = Bukkit.getPlayerExact(input);
        if (p == null) { UUID id = uuid(input); if (id != null) p = Bukkit.getPlayer(id); }
        return p != null && p.isOnline() ? p : null;
    }
    private void cancelPrevious(Player p) { TeleportRequest old = outgoing.get(p.getUniqueId()); if (old != null) cancel(old, "已取消之前的传送请求"); }

    public boolean acceptRequest(Player target, String input) {
        TeleportRequest local = getRequestByTarget(target.getUniqueId(), input);
        if (local != null) {
            if (!local.getRequester().isOnline() || local.getExpiresAt() <= System.currentTimeMillis()) { cancel(local, "请求已失效"); return false; }
            outgoing.remove(local.getRequesterUuid()); refreshInboxIfViewing(target.getUniqueId());
            boolean success = local.getRequester().teleport(target.getLocation());
            if (success) { MessageUtil.notifySuccess(target, "已接受", "已将 " + local.getRequesterName() + " 传送到你这里"); MessageUtil.notifyInfo(local.getRequester(), "传送完成", "已传送到 " + target.getName()); }
            else error(target, "传送失败", "传送被其他规则阻止");
            return success;
        }
        Incoming item = selectIncoming(target.getUniqueId(), input);
        if (item == null) { error(target, "没有请求", "当前没有待处理的传送请求"); return false; }
        if (item.accepting) { error(target, "正在处理", "请等待本次传送完成"); return false; }
        item.accepting = true;
        RequestBinding b = item.binding;
        validate(b, ignored -> {
            if (incoming.get(b.id()) != item || !connected(target, item.targetConnection)) return;
            item.location = target.getLocation().clone(); item.deadline = Math.min(b.expiresAt(), System.currentTimeMillis() + TRANSFER_TTL);
            MessageUtil.notifyInfo(target, "正在处理", "正在确认 " + b.requesterName() + " 的传送请求");
            publish(TpaPacket.Kind.ACCEPT, b, () -> cancelIncoming(item, "跨服请求未能确认"));
        }, () -> cancelIncoming(item, "玩家或服务器状态已变化，请重新申请"));
        return true;
    }
    public boolean denyRequest(Player target, String input) {
        TeleportRequest local = getRequestByTarget(target.getUniqueId(), input);
        if (local != null) { cancel(local, "对方拒绝了你的传送请求"); MessageUtil.notifyInfo(target, "已拒绝", "已拒绝传送请求"); return true; }
        Incoming item = selectIncoming(target.getUniqueId(), input);
        if (item == null) { error(target, "没有请求", "当前没有待处理的传送请求"); return false; }
        publish(TpaPacket.Kind.DENY, item.binding, () -> { }); removeIncoming(item);
        MessageUtil.notifyInfo(target, "已拒绝", "已拒绝传送请求"); return true;
    }
    private void receive(TpaPacket packet) {
        RequestBinding b = packet.request();
        if (!packet.valid(System.currentTimeMillis()) || !ready() || !Objects.equals(packet.receiver(), server())
                || !Objects.equals(b.sessionOn(server()), capabilitySession) || !scope().contains(b.sourceServer()) || !scope().contains(b.targetServer())) return;
        if (packet.kind() == TpaPacket.Kind.CANCEL) {
            tombstone(b); TeleportRequest sent = outgoing.get(b.requester());
            if (sent != null && b.equals(sent.getBinding())) finishOutgoing(sent, "对方取消了请求或已离开服务器");
            Incoming item = incoming.get(b.id()); if (item != null && b.equals(item.binding)) removeIncoming(item);
            return;
        }
        if (tombstones.containsKey(b.id())) return;
        switch (packet.kind()) {
            case REQUEST -> receiveRequest(b);
            case RECEIVED -> {
                TeleportRequest r = matchingOutgoing(b);
                if (r != null && stages.replace(b.id(), Stage.SENT, Stage.RECEIVED)) {
                    deadlines.remove(b.id()); MessageUtil.notifySuccess(r.getRequester(), "请求已发送", "已向 " + b.targetName() + " 发送传送请求");
                }
            }
            case ACCEPT -> {
                TeleportRequest r = matchingOutgoing(b);
                if (r == null || stages.get(b.id()) != Stage.RECEIVED) return;
                stages.put(b.id(), Stage.COMMITTING); deadlines.put(b.id(), System.currentTimeMillis() + TRANSFER_TTL);
                validate(b, ignored -> {
                    if (matchingOutgoing(b) != r || stages.get(b.id()) != Stage.COMMITTING) return;
                    if (!canAccessStpServer(r.getRequester(), b.targetServer())) { cancel(r, stpNoPermissionMessage(b.targetServer())); return; }
                    publish(TpaPacket.Kind.COMMIT, b, () -> cancel(r, "跨服请求未能确认"));
                }, () -> cancel(r, "玩家或服务器状态已变化，请重新申请"));
            }
            case COMMIT -> {
                Incoming item = incoming.get(b.id());
                if (item == null || !b.equals(item.binding) || !item.accepting || item.committed || item.location == null) return;
                item.committed = true;
                validate(b, ignored -> {
                    if (incoming.get(b.id()) != item || item.deadline <= System.currentTimeMillis() || !Objects.equals(playerSessions.get(b.target()), item.targetConnection)) { cancelIncoming(item, "请求已失效"); return; }
                    arrivals.put(b.requester(), new Arrival(b, item.targetConnection, item.location.clone(), item.deadline)); markDreamRtpBypass(b.requester());
                    publish(TpaPacket.Kind.READY, b, () -> cancelIncoming(item, "跨服请求未能确认"));
                }, () -> cancelIncoming(item, "玩家或服务器状态已变化，请重新申请"));
            }
            case READY -> {
                TeleportRequest r = matchingOutgoing(b);
                if (r == null || stages.get(b.id()) != Stage.COMMITTING) return;
                stages.put(b.id(), Stage.VALIDATING_SWITCH);
                validate(b, ignored -> {
                    if (matchingOutgoing(b) != r || stages.get(b.id()) != Stage.VALIDATING_SWITCH || !r.getRequester().isOnline()) return;
                    if (!canAccessStpServer(r.getRequester(), b.targetServer())) { cancel(r, stpNoPermissionMessage(b.targetServer())); return; }
                    stages.put(b.id(), Stage.SWITCHING);
                    if (!DreamServerAPI.sendPlayerToServer(r.getRequester(), b.targetServer())) { cancel(r, "切服请求失败"); return; }
                    MessageUtil.notifyInfo(r.getRequester(), "正在传送", "正在传送到 " + b.targetName());
                }, () -> cancel(r, "玩家或服务器状态已变化，请重新申请"));
            }
            case ARRIVED -> { TeleportRequest r = matchingOutgoing(b); if (r != null && stages.get(b.id()) == Stage.SWITCHING) finishOutgoing(r, null); }
            case DENY -> { TeleportRequest r = matchingOutgoing(b); if (r != null) finishOutgoing(r, "对方拒绝了你的传送请求"); }
            default -> { }
        }
    }
    private void receiveRequest(RequestBinding b) {
        if (incoming.containsKey(b.id()) || incoming.size() >= 512) return;
        Player target = Bukkit.getPlayer(b.target()); UUID connection = playerSessions.get(b.target());
        if (!connected(target, connection)) { publish(TpaPacket.Kind.CANCEL, b, () -> { }); return; }
        validate(b, ignored -> {
            if (!connected(target, connection) || tombstones.containsKey(b.id()) || incoming.containsKey(b.id())) return;
            incoming.put(b.id(), new Incoming(b, connection)); refreshInboxIfViewing(b.target()); notifyIncoming(target, b.requesterName());
            publish(TpaPacket.Kind.RECEIVED, b, () -> cancelIncoming(incoming.get(b.id()), "无法确认请求"));
        }, () -> publish(TpaPacket.Kind.CANCEL, b, () -> { }));
    }
    private void validate(RequestBinding b, Consumer<Map<String, ServerPresence>> ok, Runnable fail) {
        if (!b.valid(System.currentTimeMillis()) || !Objects.equals(b.sessionOn(server()), capabilitySession)) { fail.run(); return; }
        inspect(values -> { if (scope().contains(b.sourceServer()) && scope().contains(b.targetServer())
                && bindingMatches(b, values, System.currentTimeMillis())) ok.accept(values); else fail.run(); }, fail);
    }
    static boolean bindingMatches(RequestBinding b, Map<String, ServerPresence> values, long now) {
        if (!b.valid(now)) return false;
        ServerPresence from = values.get(b.sourceServer()), to = values.get(b.targetServer());
        if (from == null || to == null) return false;
        var a = from.capability(CAPABILITY, PROTOCOL); var z = to.capability(CAPABILITY, PROTOCOL);
        if (a == null || z == null || !b.sourceSession().equals(a.session()) || !b.targetSession().equals(z.session())) return false;
        return values.values().stream().filter(p -> p.online() && p.players().containsKey(b.requester())).count() == 1
                && values.values().stream().filter(p -> p.online() && p.players().containsKey(b.target())).count() == 1
                && from.players().containsKey(b.requester()) && to.players().containsKey(b.target());
    }
    private void publish(TpaPacket.Kind kind, RequestBinding b, Runnable failed) {
        if (!ready()) { failed.run(); return; }
        transport.publish(new TpaPacket(2, kind, server(), b)).whenComplete((ok, e) -> main(() -> { if (e != null || !Boolean.TRUE.equals(ok)) failed.run(); }));
    }
    private TeleportRequest matchingOutgoing(RequestBinding b) { TeleportRequest r = outgoing.get(b.requester()); return r != null && b.equals(r.getBinding()) ? r : null; }
    private void cancel(TeleportRequest r, String reason) {
        if (outgoing.get(r.getRequesterUuid()) != r) return;
        if (r.getBinding() != null) publish(TpaPacket.Kind.CANCEL, r.getBinding(), () -> { }); finishOutgoing(r, reason);
    }
    private void finishOutgoing(TeleportRequest r, String reason) {
        if (!outgoing.remove(r.getRequesterUuid(), r)) return;
        stages.remove(r.getRequestId()); deadlines.remove(r.getRequestId());
        if (r.getBinding() != null) tombstone(r.getBinding()); refreshInboxIfViewing(r.getTargetUuid());
        if (reason != null) error(r.getRequester(), "请求已取消", reason);
    }
    private void cancelIncoming(Incoming item, String reason) {
        if (item == null || incoming.get(item.binding.id()) != item) return;
        publish(TpaPacket.Kind.CANCEL, item.binding, () -> { }); removeIncoming(item);
        error(Bukkit.getPlayer(item.binding.target()), "请求已取消", reason);
    }
    private void removeIncoming(Incoming item) {
        incoming.remove(item.binding.id(), item);
        arrivals.computeIfPresent(item.binding.requester(), (id, a) -> a.binding.equals(item.binding) ? null : a);
        tombstone(item.binding); refreshInboxIfViewing(item.binding.target());
    }
    private void tombstone(RequestBinding b) { tombstones.put(b.id(), b.expiresAt()); }
    private void invalidateRemote(String reason) {
        List.copyOf(outgoing.values()).stream().filter(r -> r.getBinding() != null).forEach(r -> cancel(r, reason));
        List.copyOf(incoming.values()).forEach(r -> cancelIncoming(r, reason)); arrivals.clear(); claimedArrivals.clear(); directory = Map.of();
    }
    private void tick() {
        updateReadiness(); refreshDirectory(); long now = System.currentTimeMillis();
        for (TeleportRequest r : List.copyOf(outgoing.values())) if (r.getExpiresAt() <= now || deadlines.getOrDefault(r.getRequestId(), Long.MAX_VALUE) <= now) cancel(r, "请求已过期或目标未响应");
        for (Incoming i : List.copyOf(incoming.values())) if (i.binding.expiresAt() <= now || (i.accepting && i.deadline > 0 && i.deadline <= now)) cancelIncoming(i, "请求已过期");
        tombstones.entrySet().removeIf(e -> e.getValue() <= now); fastConsumed.entrySet().removeIf(e -> e.getValue() <= now);
        arrivals.entrySet().removeIf(e -> e.getValue().expiresAt <= now);
    }
    public void playerJoined(Player player) { playerSessions.put(player.getUniqueId(), UUID.randomUUID()); }
    public void playerQuit(Player player) {
        UUID id = player.getUniqueId(); playerSessions.remove(id); resolving.remove(id);
        for (TeleportRequest r : List.copyOf(outgoing.values())) if ((r.getRequesterUuid().equals(id) && stages.get(r.getRequestId()) != Stage.SWITCHING)
                || (r.getBinding() == null && r.getTargetUuid().equals(id))) cancel(r, "玩家已离开服务器");
        for (Incoming i : List.copyOf(incoming.values())) if (i.binding.target().equals(id)) cancelIncoming(i, "目标已离开服务器");
    }
    public void cancelMovingRequest(Player player) {
        resolving.remove(player.getUniqueId()); TeleportRequest r = outgoing.get(player.getUniqueId());
        if (r != null && stages.get(r.getRequestId()) != Stage.SWITCHING) cancel(r, "你移动了，传送请求已取消");
    }
    private boolean connected(Player p, UUID session) { return p != null && session != null && p.isOnline() && session.equals(playerSessions.get(p.getUniqueId())); }
    private static boolean moved(Location a, Location b) { return !Objects.equals(a.getWorld(), b.getWorld()) || a.getBlockX() != b.getBlockX() || a.getBlockY() != b.getBlockY() || a.getBlockZ() != b.getBlockZ(); }

    /** One ticket shared by Paper spawn and join fallback; no remote I/O or entity lookup. */
    public Location consumeArrival(UUID id) {
        Arrival a = arrivals.remove(id);
        if (a == null || !ready() || a.expiresAt <= System.currentTimeMillis() || !Objects.equals(capabilitySession, a.binding.targetSession())
                || !Objects.equals(playerSessions.get(a.binding.target()), a.targetConnection)) return null;
        claimedArrivals.put(id, a);
        return a.location.clone();
    }
    public void completeArrival(UUID id, boolean success) {
        Arrival a = claimedArrivals.remove(id);
        if (a == null) return;
        if (success) fastConsumed.put(id, System.currentTimeMillis() + TRANSFER_TTL);
        main(() -> {
            Incoming i = incoming.get(a.binding.id());
            if (success) {
                if (i != null) removeIncoming(i);
                publish(TpaPacket.Kind.ARRIVED, a.binding, () -> { });
                Player player = Bukkit.getPlayer(id);
                if (player != null) MessageUtil.notifyInfo(player, "传送完成", "已传送到 " + a.binding.targetName());
            } else if (i != null) cancelIncoming(i, "传送被其他规则阻止");
        });
    }
    public boolean wasFastConsumed(UUID id) { return fastConsumed.getOrDefault(id, 0L) > System.currentTimeMillis(); }
    private void markDreamRtpBypass(UUID id) {
        try { Class.forName("com.liuchangking.dreamrtp.DreamRTP").getMethod("skipNextNewPlayerRtp", UUID.class, long.class).invoke(null, id, TRANSFER_TTL); }
        catch (ClassNotFoundException ignored) { }
        catch (ReflectiveOperationException | LinkageError e) { getLogger().warning("DreamRTP bypass notification failed: " + e.getClass().getSimpleName()); }
    }
    public TeleportRequest getRequestByRequester(UUID id) { return outgoing.get(id); }
    public TeleportRequest getRequestByTarget(UUID id) { return getRequestByTarget(id, null); }
    public TeleportRequest getRequestByTarget(UUID id, String name) { return outgoing.values().stream().filter(r -> r.getBinding() == null && r.getTargetUuid().equals(id) && (r.getRequestId().toString().equals(name) || matches(name, r.getRequesterUuid(), r.getRequesterName()))).reduce((a,b) -> b).orElse(null); }
    public List<TeleportRequest> getLocalRequestsForTarget(UUID id) { return outgoing.values().stream().filter(r -> r.getBinding() == null && r.getTargetUuid().equals(id)).toList(); }
    public List<RemoteTeleportRequest> getRemoteRequests(UUID id) { return incoming.values().stream().filter(r -> r.binding.target().equals(id)).map(r -> new RemoteTeleportRequest(r.binding)).toList(); }
    private Incoming selectIncoming(UUID id, String name) { return incoming.values().stream().filter(r -> r.binding.target().equals(id) && (r.binding.id().toString().equals(name) || matches(name, r.binding.requester(), r.binding.requesterName()))).reduce((a,b) -> b).orElse(null); }
    public List<String> getRequesters(UUID id) { List<String> names = new ArrayList<>(); getLocalRequestsForTarget(id).forEach(r -> names.add(r.getRequesterName())); getRemoteRequests(id).forEach(r -> names.add(r.getRequesterName())); return names; }
    private static boolean matches(String input, UUID id, String name) { return input == null || id.toString().equalsIgnoreCase(input) || name.equalsIgnoreCase(input); }
    private static UUID uuid(String text) { try { return UUID.fromString(text); } catch (IllegalArgumentException e) { return null; } }
    public void refreshInboxIfViewing(UUID id) { Player p = Bukkit.getPlayer(id); if (p != null && gui != null) gui.refreshInboxIfViewing(p); }
    private boolean canAccessStpServer(Player player, String sid) {
        if (sid == null || !scope().contains(sid)) return false;
        Plugin stp = Bukkit.getPluginManager().getPlugin("STP"); if (stp == null || !stp.isEnabled()) return true;
        try { return Boolean.TRUE.equals(stp.getClass().getMethod("canPlayerAccessServer", Player.class, String.class).invoke(stp, player, sid)); }
        catch (ReflectiveOperationException | LinkageError e) { return false; }
    }
    private String stpNoPermissionMessage(String sid) {
        Plugin stp = Bukkit.getPluginManager().getPlugin("STP");
        try { if (stp != null && stp.isEnabled()) { Object text = stp.getClass().getMethod("getServerNoPermissionMessage", String.class).invoke(stp, sid); if (text instanceof String s && !s.isBlank()) return s; } }
        catch (ReflectiveOperationException | LinkageError ignored) { }
        return "没有权限传送到该服务器";
    }
    public void status(CommandSender sender) {
        sender.sendMessage("DreamTPA v2: server=" + server() + " ready=" + ready() + " registered=" + (capabilitySession != null)
                + " directoryAgeMs=" + (System.currentTimeMillis() - directoryAt) + " outgoing=" + outgoing.size() + " incoming=" + incoming.size() + " arrivals=" + arrivals.size());
        directory.values().stream().sorted(Comparator.comparing(ServerPresence::serverId)).forEach(p -> sender.sendMessage(p.serverId() + ": " + (!p.online() ? "OFFLINE" : p.bootId() == null ? "UNKNOWN" : p.capability(CAPABILITY, PROTOCOL) == null ? "UNSUPPORTED" : "READY")));
    }
    private void main(Runnable action) { if (!active || !isEnabled()) return; if (Bukkit.isPrimaryThread()) action.run(); else Bukkit.getScheduler().runTask(this, () -> { if (active) action.run(); }); }
    private static void notifyIncoming(Player p, String requester) { MessageUtil.notifyInfo(p, "传送请求", requester + " 请求传送到你这里，输入 /tpaccept 同意或 /tpdeny 拒绝"); }
    private static void error(Player p, String title, String message) { if (p != null && p.isOnline()) MessageUtil.notifyError(p, title, message); }
}
