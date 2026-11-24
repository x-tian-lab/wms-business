package local.wms;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Database locks, shared by every instance; all multi-key acquisitions are sorted. */
@Component
public class StockLocks {
    private final JdbcTemplate db;
    private final boolean mysql;
    public StockLocks(JdbcTemplate db) throws java.sql.SQLException {
        this.db=db;
        try(var c=Objects.requireNonNull(db.getDataSource()).getConnection()) {mysql=c.getMetaData().getDatabaseProductName().equals("MySQL");}
    }
    public static String digest(String value) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    public static String stock(long product,long location,String batch) {return "stock:"+product+":"+location+":"+batch;}
    public void acquire(Collection<String> keys) {
        for(String key:new TreeSet<>(keys.stream().map(StockLocks::digest).toList())) {
            if(mysql)db.update("INSERT INTO inventory_lock(lock_key) VALUES(?) ON DUPLICATE KEY UPDATE lock_key=lock_key",key);
            else db.update("MERGE INTO inventory_lock(lock_key) KEY(lock_key) VALUES(?)",key);
            db.queryForList("SELECT lock_key FROM inventory_lock WHERE lock_key=? FOR UPDATE",key);
        }
    }
    public void reserveRequest(long user,String key,String hash) {
        if(mysql)db.update("INSERT INTO document_request(user_id,request_key,payload_hash) VALUES(?,?,?) ON DUPLICATE KEY UPDATE request_key=request_key",user,key,hash);
        else {
            // Serialize only this request key before testing existence. Never overwrite its original hash.
            acquire(List.of("request:"+user+":"+key));
            db.update("INSERT INTO document_request(user_id,request_key,payload_hash) SELECT ?,?,? WHERE NOT EXISTS (SELECT 1 FROM document_request WHERE user_id=? AND request_key=?)",user,key,hash,user,key);
        }
    }
}
