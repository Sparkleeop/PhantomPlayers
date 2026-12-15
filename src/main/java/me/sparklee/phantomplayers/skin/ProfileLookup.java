package me.sparklee.phantomplayers.skin;

public interface ProfileLookup {

    default void shutdown() {
    }

    LookupOutcome lookup(String username) throws Exception;
}
