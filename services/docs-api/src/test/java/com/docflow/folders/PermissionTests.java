package com.docflow.folders;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PermissionTests {

    @Test
    void eachLevelIncludesTheOnesBelowIt() {
        assertThat(Permission.MANAGE.includes(Permission.EDIT)).isTrue();
        assertThat(Permission.MANAGE.includes(Permission.VIEW)).isTrue();
        assertThat(Permission.EDIT.includes(Permission.VIEW)).isTrue();
        assertThat(Permission.EDIT.includes(Permission.EDIT)).isTrue();
        assertThat(Permission.VIEW.includes(Permission.EDIT)).isFalse();
        assertThat(Permission.EDIT.includes(Permission.MANAGE)).isFalse();
    }

    @Test
    void levelsMatchTheNumbersThePermissionQueryUses() {
        assertThat(Permission.ofLevel(1)).isEqualTo(Permission.VIEW);
        assertThat(Permission.ofLevel(2)).isEqualTo(Permission.EDIT);
        assertThat(Permission.ofLevel(3)).isEqualTo(Permission.MANAGE);
    }
}
