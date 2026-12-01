package com.docflow.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.docflow.IntegrationTest;
import com.docflow.TestUsers;
import org.junit.jupiter.api.Test;

/**
 * Tenants can't see or touch each other's data, at every layer: the API, the tenant claim check,
 * row-level security in Postgres (which also covers hand-written SQL), and composite foreign keys.
 */
class TenancyTests extends IntegrationTest {

    @Test
    void anotherTenantsFoldersAndDocumentsDoNotExistForYou() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long document = createDocument(TestUsers.FRED, folder, "Acme only", randomContent()).get("id").asLong();

        // Gary is globex's ADMIN (MANAGE on everything in *his* tenant).
        performGet("/api/folders/" + folder, TestUsers.GARY).andExpect(status().isNotFound());
        performGet("/api/documents/" + document, TestUsers.GARY).andExpect(status().isNotFound());
        performGet("/api/documents/" + document + "/history", TestUsers.GARY).andExpect(status().isNotFound());
        assertThat(get("/api/folders", TestUsers.GARY).get("folders").valueStream()
                .map(f -> f.get("id").asLong()).toList()).doesNotContain(folder);
        assertThat(get("/api/audit?limit=200", TestUsers.GARY).valueStream()
                .map(e -> e.get("entityId").asString()).toList()).doesNotContain(String.valueOf(document));
    }

    @Test
    void rowLevelSecurityLimitsEvenHandWrittenSqlToTheTransactionsTenant() throws Exception {
        long folder = folderFor(TestUsers.ALICE, TestUsers.FRED);
        long document = createDocument(TestUsers.FRED, folder, "RLS", randomContent()).get("id").asLong();
        String sql = "SELECT count(*) FROM documents WHERE id = " + document; // no tenant filter on purpose

        assertThat(countAs("acme", sql)).isEqualTo(1);
        assertThat(countAs("globex", sql)).isZero();
        assertThat(countAs(null, sql)).as("no tenant set: sees nothing").isZero();
        assertThat(countAs(null, "SELECT count(*) FROM audit_events")).isZero();
    }

    @Test
    void rowLevelSecurityRefusesWritingRowsForAnotherTenant() {
        assertThatThrownBy(() -> asApp("globex", jdbc -> jdbc.sql("""
                INSERT INTO folders (tenant_id, name, created_by, created_at, updated_by, updated_at)
                VALUES ('acme', 'Planted by globex', 'gary', now(), 'gary', now())
                """).update()))
                .hasStackTraceContaining("row-level security");
    }

    @Test
    void theTenantSettingDoesNotOutliveItsTransaction() {
        asApp("acme", jdbc -> jdbc.sql("SELECT count(*) FROM folders").query(Long.class).single());
        // The same pooled connections, no tenant now: set_config(..., true) was local to that transaction.
        assertThat(countAs(null, "SELECT count(*) FROM folders")).isZero();
    }

    @Test
    void compositeForeignKeysStopCrossTenantLinksEvenForTheSuperuser() throws Exception {
        long acmeFolder = folderFor(TestUsers.ALICE, TestUsers.FRED);

        assertThatThrownBy(() -> superuser().sql("""
                INSERT INTO folders (tenant_id, parent_id, name, created_by, created_at, updated_by, updated_at)
                VALUES ('globex', :parent, 'Child in another tenant', 'x', now(), 'x', now())
                """).param("parent", acmeFolder).update())
                .hasStackTraceContaining("folders_parent_fk");
    }

    @Test
    void aTokenWithoutAKnownTenantIsRefused() throws Exception {
        performGet("/api/folders", TestUsers.HOMELESS)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("no_tenant"));
        performGet("/api/folders", TestUsers.STRANGER)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("unknown_tenant"));
    }

    @Test
    void meTellsTheAppWhichCompanyTheUserBelongsTo() throws Exception {
        var me = get("/api/me", TestUsers.LIAM);
        assertThat(me.get("tenantId").asString()).isEqualTo("acme");
        assertThat(me.get("tenantName").asString()).isEqualTo("Acme Corporation");
        assertThat(me.get("groups").get(0).asString()).isEqualTo("legal");
    }

    /** Runs a count query as the app's login, in a transaction set to {@code tenantId} (null: no tenant). */
    private long countAs(String tenantId, String sql) {
        return asApp(tenantId, jdbc -> jdbc.sql(sql).query(Long.class).single());
    }
}
