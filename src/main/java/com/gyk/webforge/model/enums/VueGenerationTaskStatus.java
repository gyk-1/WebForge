package com.gyk.webforge.model.enums;

public enum VueGenerationTaskStatus {

    QUEUED(true),
    GENERATING(true),
    BUILD_QUEUED(true),
    BUILDING(true),
    READY(false),
    NO_CHANGE(false),
    GEN_FAILED(false),
    BUILD_FAILED(false);

    private final boolean active;

    VueGenerationTaskStatus(boolean active) {
        this.active = active;
    }

    public boolean isActive() {
        return active;
    }
}
