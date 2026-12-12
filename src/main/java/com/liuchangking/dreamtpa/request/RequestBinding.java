package com.liuchangking.dreamtpa.request;

import java.util.UUID;

/** Immutable routing and lifetime identity. A request never follows a player to another server. */
public record RequestBinding(UUID id, UUID requester, String requesterName, UUID target, String targetName,
                             String sourceServer, String targetServer, UUID sourceSession, UUID targetSession,
                             long createdAt, long expiresAt) {
    public boolean valid(long now) {
        return id != null && requester != null && target != null && !requester.equals(target)
                && requesterName != null && !requesterName.isBlank() && requesterName.length() <= 64
                && targetName != null && !targetName.isBlank() && targetName.length() <= 64
                && sourceServer != null && !sourceServer.isBlank() && sourceServer.length() <= 128
                && targetServer != null && !targetServer.isBlank() && targetServer.length() <= 128
                && !sourceServer.equals(targetServer) && sourceSession != null && targetSession != null
                && createdAt > 0 && createdAt <= now + 2000 && expiresAt > now
                && expiresAt > createdAt && expiresAt - createdAt <= 600_000L;
    }

    public UUID sessionOn(String server) {
        return sourceServer.equals(server) ? sourceSession : targetServer.equals(server) ? targetSession : null;
    }
}
