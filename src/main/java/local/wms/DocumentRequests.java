package local.wms;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@Service
public class DocumentRequests {
    private final Warehouse warehouse;private final JdbcTemplate db;private final ObjectMapper json;private final StockLocks locks;
    public DocumentRequests(Warehouse warehouse,JdbcTemplate db,ObjectMapper json,StockLocks locks){this.warehouse=warehouse;this.db=db;this.json=json;this.locks=locks;}
    @Transactional public long create(Warehouse.Draft body,long user,String key) {
        if(key==null)return warehouse.create(body,user);
        if(!key.matches("[A-Za-z0-9:_-]{8,120}"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid Idempotency-Key");
        String hash;
        try{hash=StockLocks.digest(json.writeValueAsString(body));}catch(Exception e){throw new IllegalArgumentException(e);}
        locks.reserveRequest(user,key,hash);
        var row=db.queryForMap("SELECT * FROM document_request WHERE user_id=? AND request_key=? FOR UPDATE",user,key);
        if(!hash.equals(row.get("payload_hash")))throw new ResponseStatusException(HttpStatus.CONFLICT,"Idempotency key already used with different content");
        if(row.get("document_id")!=null)return ((Number)row.get("document_id")).longValue();
        long id=warehouse.create(body,user);
        db.update("UPDATE document_request SET document_id=? WHERE user_id=? AND request_key=?",id,user,key);return id;
    }
}
