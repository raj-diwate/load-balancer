package io.github.raj_diwate.lb.config;

import java.util.List;

/**
 * What a reload did.
 *
 * @param applied         changes now in effect, in plain words
 * @param restartRequired settings that changed in the file but only take effect after a restart
 */
public record ReloadResult(List<String> applied, List<String> restartRequired) {

    public boolean changedAnything() {
        return !applied.isEmpty() || !restartRequired.isEmpty();
    }
}
