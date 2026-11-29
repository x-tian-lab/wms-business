package local.wms;

import jakarta.annotation.PostConstruct;
import java.sql.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Additive upgrade for pre-existing databases, indexes, and MySQL collation safety. */
@Component
public class SchemaUpgrade {
    private static final List<String[]> INDEXES = List.of(
        new String[]{"master_record", "idx_master_kind_active_parent", "kind, active, parent_id"},
        new String[]{"master_record", "idx_master_parent", "parent_id"},
        new String[]{"document_line", "idx_doc_line_doc", "document_id"},
        new String[]{"document_line", "idx_doc_line_product", "product_id"},
        new String[]{"document_line", "idx_doc_line_loc", "location_id"},
        new String[]{"document_line", "idx_doc_line_target", "target_location_id"},
        new String[]{"warehouse_document", "idx_doc_status_created", "status, created_at"},
        new String[]{"warehouse_document", "idx_doc_warehouse", "warehouse_id"},
        new String[]{"warehouse_document", "idx_doc_partner", "partner_id"},
        new String[]{"inventory", "idx_inv_location", "location_id"},
        new String[]{"inventory", "idx_inv_expiry", "expiry_date"},
        new String[]{"stock_event", "idx_event_doc", "document_id"},
        new String[]{"stock_event", "idx_event_created", "created_at"},
        new String[]{"document_request", "idx_doc_req_doc", "document_id"}
    );

    private final JdbcTemplate db;
    private final StockLocks locks;

    public SchemaUpgrade(JdbcTemplate db, StockLocks locks) {
        this.db = db;
        this.locks = locks;
    }

    @PostConstruct
    public void upgrade() throws SQLException {
        locks.withAdvisoryLock("wms-business-schema", () -> {
            runUpgrade();
            return null;
        });
    }

    private void runUpgrade() throws SQLException {
        Set<String> docColumns = tableColumns("warehouse_document");
        for (var column : Map.of(
            "partner_id", "BIGINT NULL",
            "warehouse_id", "BIGINT NULL",
            "business_type", "VARCHAR(30) NOT NULL DEFAULT 'OTHER'"
        ).entrySet()) {
            if (!docColumns.contains(column.getKey())) {
                db.execute("ALTER TABLE warehouse_document ADD COLUMN " + column.getKey() + " " + column.getValue());
            }
        }

        Set<String> reqColumns = tableColumns("document_request");
        if (!reqColumns.contains("created_at")) {
            db.execute("ALTER TABLE document_request ADD COLUMN created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP");
        }

        // Old single-warehouse documents can be linked without guessing. Mixed ones remain unassigned.
        for (var r : db.queryForList(
            "SELECT d.id, MIN(z.parent_id) AS warehouse_id, COUNT(DISTINCT z.parent_id) AS warehouses " +
            "FROM warehouse_document d " +
            "JOIN document_line l ON l.document_id = d.id " +
            "JOIN master_record p ON p.id = l.location_id " +
            "JOIN master_record z ON z.id = p.parent_id " +
            "WHERE d.warehouse_id IS NULL GROUP BY d.id"
        )) {
            if (((Number) r.get("warehouses")).intValue() == 1) {
                db.update("UPDATE warehouse_document SET warehouse_id=? WHERE id=?", r.get("warehouse_id"), r.get("id"));
            }
        }

        ensureIndexes();
        if (locks.isMysql()) {
            ensureMysqlBinaryCollations();
        }
    }

    private Set<String> tableColumns(String tableName) throws SQLException {
        Set<String> columns = new HashSet<>();
        try (Connection c = Objects.requireNonNull(db.getDataSource()).getConnection();
             ResultSet tables = c.getMetaData().getTables(c.getCatalog(), null, "%", new String[]{"TABLE"})) {
            while (tables.next()) {
                if (tableName.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                    try (ResultSet cs = c.getMetaData().getColumns(c.getCatalog(), tables.getString("TABLE_SCHEM"), tables.getString("TABLE_NAME"), "%")) {
                        while (cs.next()) {
                            columns.add(cs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
        }
        return columns;
    }

    private void ensureIndexes() throws SQLException {
        Map<String, Set<String>> existingByTable = new HashMap<>();
        try (Connection c = Objects.requireNonNull(db.getDataSource()).getConnection();
             ResultSet tables = c.getMetaData().getTables(c.getCatalog(), null, "%", new String[]{"TABLE"})) {
            while (tables.next()) {
                String actualName = tables.getString("TABLE_NAME");
                String schema = tables.getString("TABLE_SCHEM");
                Set<String> idxSet = new HashSet<>();
                try (ResultSet idxs = c.getMetaData().getIndexInfo(c.getCatalog(), schema, actualName, false, false)) {
                    while (idxs.next()) {
                        String idxName = idxs.getString("INDEX_NAME");
                        if (idxName != null) {
                            idxSet.add(idxName.toLowerCase(Locale.ROOT));
                        }
                    }
                }
                existingByTable.put(actualName.toLowerCase(Locale.ROOT), idxSet);
            }
        }
        for (String[] spec : INDEXES) {
            String table = spec[0];
            String idxName = spec[1];
            String cols = spec[2];
            Set<String> existing = existingByTable.getOrDefault(table, Set.of());
            if (!existing.contains(idxName.toLowerCase(Locale.ROOT))) {
                db.execute("CREATE INDEX " + idxName + " ON " + table + "(" + cols + ")");
            }
        }
    }

    private void ensureMysqlBinaryCollations() {
        List<String[]> targets = List.of(
            new String[]{"app_role", "code", "VARCHAR(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL"},
            new String[]{"role_permission", "role_code", "VARCHAR(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL"},
            new String[]{"app_user", "role", "VARCHAR(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL"},
            new String[]{"document_request", "request_key", "VARCHAR(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL"}
        );
        try (Connection conn = Objects.requireNonNull(db.getDataSource()).getConnection()) {
            List<String> alters = new ArrayList<>();
            for (String[] t : targets) {
                try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?"
                )) {
                    ps.setString(1, t[0]);
                    ps.setString(2, t[1]);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && !"utf8mb4_bin".equalsIgnoreCase(rs.getString(1))) {
                            alters.add("ALTER TABLE " + t[0] + " MODIFY " + t[1] + " " + t[2]);
                        }
                    }
                }
            }
            if (!alters.isEmpty()) {
                try (Statement st = conn.createStatement()) {
                    st.execute("SET FOREIGN_KEY_CHECKS=0");
                    try {
                        for (String sql : alters) {
                            st.execute(sql);
                        }
                    } finally {
                        st.execute("SET FOREIGN_KEY_CHECKS=1");
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to verify MySQL column collations", e);
        }
    }
}
