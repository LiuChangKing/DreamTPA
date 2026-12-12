package com.liuchangking.dreamtpa.request;

import java.util.UUID;

public class RemoteTeleportRequest {
    private final UUID requesterUuid;
    private final String requesterName;
    private final RequestBinding binding;

    public RemoteTeleportRequest(UUID requesterUuid, String requesterName) {
        this.requesterUuid = requesterUuid;
        this.requesterName = requesterName;
        this.binding = null;
    }

    public RemoteTeleportRequest(RequestBinding binding) {
        this.requesterUuid = binding.requester(); this.requesterName = binding.requesterName();
        this.binding = binding;
    }
    public RequestBinding getBinding() { return binding; }

    public UUID getRequesterUuid() {
        return requesterUuid;
    }

    public String getRequesterName() {
        return requesterName;
    }
}
