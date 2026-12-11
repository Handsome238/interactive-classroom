package edu.classroom.interaction.domain;

public enum CallState {
    INVITED, CONNECTING, ACTIVE, ENDED, DECLINED, EXPIRED;

    public boolean isCurrent() {
        return this == INVITED || this == CONNECTING || this == ACTIVE;
    }

    public boolean usesDeadline() {
        return this == INVITED || this == CONNECTING;
    }

    public boolean allowsAudio() {
        return this == CONNECTING || this == ACTIVE;
    }
}
