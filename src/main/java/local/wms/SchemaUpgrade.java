package local.wms;

import jakarta.annotation.PostConstruct;
import java.sql.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Additive upgrade for pre-existing v0.1 databases. Never drops user tables. */
@Component
public class SchemaUpgrade {
    private final JdbcTemplate db;
    public SchemaUpgrade(JdbcTemplate db) {this.db=db;}
    @PostConstruct public void upgrade() throws SQLException {
        Set<String> columns=new HashSet<>();
        try(Connection c=Objects.requireNonNull(db.getDataSource()).getConnection();
            ResultSet tables=c.getMetaData().getTables(c.getCatalog(),null,"%",new String[]{"TABLE"})) {
            while(tables.next()) if("warehouse_document".equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                try(ResultSet cs=c.getMetaData().getColumns(c.getCatalog(),tables.getString("TABLE_SCHEM"),tables.getString("TABLE_NAME"),"%")) {
                    while(cs.next()) columns.add(cs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
        }
        for(var column:Map.of("partner_id","BIGINT NULL","warehouse_id","BIGINT NULL","business_type","VARCHAR(30) NOT NULL DEFAULT 'OTHER'").entrySet()) {
            if(!columns.contains(column.getKey())) db.execute("ALTER TABLE warehouse_document ADD COLUMN "+column.getKey()+" "+column.getValue());
        }
        // Old single-warehouse documents can be linked without guessing. Mixed ones remain unassigned.
        for(var r:db.queryForList("SELECT d.id,MIN(z.parent_id) AS warehouse_id,COUNT(DISTINCT z.parent_id) AS warehouses FROM warehouse_document d JOIN document_line l ON l.document_id=d.id JOIN master_record p ON p.id=l.location_id JOIN master_record z ON z.id=p.parent_id WHERE d.warehouse_id IS NULL GROUP BY d.id")) {
            if(((Number)r.get("warehouses")).intValue()==1) db.update("UPDATE warehouse_document SET warehouse_id=? WHERE id=?",r.get("warehouse_id"),r.get("id"));
        }
    }
}
