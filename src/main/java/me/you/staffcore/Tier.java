package me.you.staffcore;

public enum Tier {
    MEMBER,
    ADMIN,
    MANAGER,
    OWNER;

    public boolean atLeast(Tier required) {
        return ordinal() >= required.ordinal();
    }
}
