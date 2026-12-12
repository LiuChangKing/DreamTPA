package com.liuchangking.dreamtpa.transport;

import com.liuchangking.dreamtpa.request.RequestBinding;

public record TpaPacket(int version, Kind kind, String senderServer, RequestBinding request) {
    public enum Kind { REQUEST, RECEIVED, ACCEPT, COMMIT, READY, ARRIVED, DENY, CANCEL }
    public boolean valid(long now) {
        if (version != 2 || kind == null || request == null || !request.valid(now)) return false;
        return switch (kind) {
            case REQUEST, COMMIT -> request.sourceServer().equals(senderServer);
            case RECEIVED, ACCEPT, READY, ARRIVED, DENY -> request.targetServer().equals(senderServer);
            case CANCEL -> request.sourceServer().equals(senderServer) || request.targetServer().equals(senderServer);
        };
    }
    public String receiver() {
        return request.sourceServer().equals(senderServer) ? request.targetServer() : request.sourceServer();
    }
}
