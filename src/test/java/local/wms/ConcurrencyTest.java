package local.wms;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(properties={"spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:tests;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1}","wms.jwt-secret=test-secret-at-least-thirty-two-characters","wms.admin-password=test-admin-password"})
class ConcurrencyTest {
    @Autowired Warehouse w;@Autowired DocumentRequests requests;@Autowired JdbcTemplate db;@Autowired StockLocks locks;@Autowired PlatformTransactionManager tm;
    long product,a,b;
    @BeforeEach void reset(){
        for(String t:List.of("document_request","stock_event","document_line","warehouse_document","inventory","master_record"))db.update("DELETE FROM "+t);
        long wh=w.saveMaster("warehouse",null,new Warehouse.Master("W","仓",null,Map.of()));
        long zone=w.saveMaster("zone",null,new Warehouse.Master("Z","区",wh,Map.of()));
        a=w.saveMaster("location",null,new Warehouse.Master("A","位A",zone,Map.of()));b=w.saveMaster("location",null,new Warehouse.Master("B","位B",zone,Map.of()));
        product=w.saveMaster("product",null,new Warehouse.Master("P","商品",null,Map.of()));
    }
    Warehouse.Line line(long loc,Long target,int n){return new Warehouse.Line(product,loc,target,"B",BigDecimal.valueOf(n),BigDecimal.ONE,null,null);}
    Warehouse.Draft draft(long loc,int n){return new Warehouse.Draft("INBOUND","",List.of(line(loc,null,n)));}
    long submitted(Warehouse.Draft draft){long id=w.create(draft,1);w.submit(id);return id;}
    @Test void concurrentDuplicateRequestsCreateOneDraft() throws Exception {
        try(var pool=Executors.newFixedThreadPool(2)){
            var gate=new CountDownLatch(1);Callable<Long> create=()->{gate.await();return requests.create(draft(a,10),1,"retry-123456");};
            var x=pool.submit(create);var y=pool.submit(create);gate.countDown();assertEquals(x.get(15,TimeUnit.SECONDS),y.get(15,TimeUnit.SECONDS));
        }
        assertEquals(1L,db.queryForObject("SELECT COUNT(*) FROM warehouse_document",Long.class));
    }
    @Test void reusedKeyWithDifferentPayloadIsConflictAndUserKeysAreIsolated(){
        long first=requests.create(draft(a,10),1,"retry-123456");
        var error=assertThrows(ResponseStatusException.class,()->requests.create(draft(a,20),1,"retry-123456"));assertEquals(409,error.getStatusCode().value());
        assertNotEquals(first,requests.create(draft(a,10),2,"retry-123456"));
    }
    @Test void unrelatedStockKeyDoesNotWaitForHeldStockLock() throws Exception {
        long id=submitted(draft(b,10));var locked=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)){
            var holder=pool.submit(()->new TransactionTemplate(tm).execute(status->{locks.acquire(List.of(StockLocks.stock(product,a,"B")));locked.countDown();try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}return null;}));
            try{assertTrue(locked.await(5,TimeUnit.SECONDS));pool.submit(()->w.approve(id,1)).get(3,TimeUnit.SECONDS);}
            finally{release.countDown();holder.get(5,TimeUnit.SECONDS);}
        }
    }
    @Test void oppositeMovesCompleteWithoutDeadlockAndConserveStock() throws Exception {
        w.approve(submitted(draft(a,100)),1);w.approve(submitted(draft(b,100)),1);
        long x=submitted(new Warehouse.Draft("MOVE","",List.of(line(a,b,10)))),y=submitted(new Warehouse.Draft("MOVE","",List.of(line(b,a,20))));
        try(var pool=Executors.newFixedThreadPool(2)){
            var gate=new CountDownLatch(1);var f=pool.submit(()->{gate.await();w.approve(x,1);return true;});var g=pool.submit(()->{gate.await();w.approve(y,1);return true;});gate.countDown();assertTrue(f.get(15,TimeUnit.SECONDS));assertTrue(g.get(15,TimeUnit.SECONDS));
        }
        assertEquals(0,new BigDecimal("200").compareTo(db.queryForObject("SELECT SUM(quantity) FROM inventory",BigDecimal.class)));
        assertEquals(0,new BigDecimal("110").compareTo(db.queryForObject("SELECT quantity FROM inventory WHERE location_id=?",BigDecimal.class,a)));
    }
    @Test void concurrentInboundToInitiallyMissingBatchBothCommit() throws Exception {
        long x=submitted(draft(a,100)),y=submitted(draft(a,100));
        try(var pool=Executors.newFixedThreadPool(2)){
            var gate=new CountDownLatch(1);var f=pool.submit(()->{gate.await();w.approve(x,1);return true;});var g=pool.submit(()->{gate.await();w.approve(y,1);return true;});gate.countDown();assertTrue(f.get(15,TimeUnit.SECONDS));assertTrue(g.get(15,TimeUnit.SECONDS));
        }
        assertEquals(0,new BigDecimal("200").compareTo(db.queryForObject("SELECT SUM(quantity) FROM inventory",BigDecimal.class)));
        assertEquals(2L,db.queryForObject("SELECT COUNT(*) FROM stock_event",Long.class));
    }
    @Test void mixedCaseBatchSharesLocksAndOutboundAvailability() throws Exception {
        w.approve(submitted(new Warehouse.Draft("INBOUND","",List.of(new Warehouse.Line(product,a,null,"B1",BigDecimal.valueOf(100),BigDecimal.ONE,null,null)))),1);
        assertThrows(ResponseStatusException.class,()->w.create(new Warehouse.Draft("OUTBOUND","",List.of(
            new Warehouse.Line(product,a,null,"B1",BigDecimal.valueOf(60),BigDecimal.ONE,null,null),
            new Warehouse.Line(product,a,null,"b1",BigDecimal.valueOf(60),BigDecimal.ONE,null,null)
        )),1));
        w.approve(submitted(new Warehouse.Draft("INBOUND","",List.of(new Warehouse.Line(product,b,null,"b1",BigDecimal.valueOf(100),BigDecimal.ONE,null,null)))),1);
        long x=submitted(new Warehouse.Draft("MOVE","",List.of(new Warehouse.Line(product,a,b,"B1",BigDecimal.valueOf(10),BigDecimal.ONE,null,null))));
        long y=submitted(new Warehouse.Draft("MOVE","",List.of(new Warehouse.Line(product,b,a,"b1",BigDecimal.valueOf(20),BigDecimal.ONE,null,null))));
        try(var pool=Executors.newFixedThreadPool(2)){
            var gate=new CountDownLatch(1);
            var f=pool.submit(()->{gate.await();w.approve(x,1);return true;});
            var g=pool.submit(()->{gate.await();w.approve(y,1);return true;});
            gate.countDown();
            assertTrue(f.get(15,TimeUnit.SECONDS));
            assertTrue(g.get(15,TimeUnit.SECONDS));
        }
        assertEquals(0,new BigDecimal("110").compareTo(db.queryForObject("SELECT quantity FROM inventory WHERE location_id=? AND batch='B1'",BigDecimal.class,a)));
    }
    @Test void deleteDraftClearsIdempotencyRecordForFreshRetry() {
        long first=requests.create(draft(a,10),1,"delete-retry-key");
        w.deleteDraft(first);
        long second=requests.create(draft(a,10),1,"delete-retry-key");
        assertNotEquals(first,second);
    }
}
