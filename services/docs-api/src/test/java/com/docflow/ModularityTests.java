package com.docflow;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

/**
 * The module rules, checked on every build (Spring Modulith, no Spring context needed): modules
 * only use each other's public types, and their dependencies form no cycle. E.g. folders may not
 * depend on documents: documents asks folders for permissions, never the other way round.
 */
class ModularityTests {

    @Test
    void modulesRespectTheirBoundaries() {
        ApplicationModules.of(DocflowApplication.class).verify();
    }
}
