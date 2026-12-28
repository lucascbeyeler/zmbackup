package io.zmbackup.core.domain;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/** freeBytes is the space expected to be free after the rotation, or empty when the storage cannot tell. */
public record SpaceRotationResult(List<BackupSession> removed, OptionalLong freeBytes, long minimumFreeBytes) {

    public SpaceRotationResult {
        Objects.requireNonNull(removed, "removed must not be null");
        Objects.requireNonNull(freeBytes, "freeBytes must not be null");
        removed = List.copyOf(removed);
    }

    public boolean belowMinimum() {
        return freeBytes.isPresent() && freeBytes.getAsLong() < minimumFreeBytes;
    }
}
