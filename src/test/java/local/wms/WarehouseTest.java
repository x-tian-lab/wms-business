package local.wms;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.springframework.mock.web.MockMultipartFile;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;

@SpringBootTest(properties={"spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:tests;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1}","wms.jwt-secret=test-secret-at-least-thirty-two-characters","wms.admin-password=test-admin-password"})
@AutoConfigureMockMvc
class WarehouseTest {
    @Autowired Warehouse w;
    @Autowired JdbcTemplate db;
    @Autowired Auth auth;
    @Autowired MockMvc mvc;
    long product,location,target;
    @BeforeEach void reset() {
        for(String t:List.of("stock_event","document_line","warehouse_document","inventory","master_record","revoked_token")) db.update("DELETE FROM "+t);
        db.update("DELETE FROM app_user WHERE username<>'admin'");
        long warehouse=w.saveMaster("warehouse",null,new Warehouse.Master("W","主仓",null,Map.of()));
        long zone=w.saveMaster("zone",null,new Warehouse.Master("Z","A区",warehouse,Map.of()));
        location=w.saveMaster("location",null,new Warehouse.Master("L1","一号位",zone,Map.of()));
        target=w.saveMaster("location",null,new Warehouse.Master("L2","二号位",zone,Map.of()));
        product=w.saveMaster("product",null,new Warehouse.Master("P","充电器",null,Map.of("minStock",10,"maxStock",200)));
    }
    Warehouse.Line line(String n) {return new Warehouse.Line(product,location,null,"B1",new BigDecimal(n),BigDecimal.ONE,null,null);}
    long draft(String kind,Warehouse.Line... lines) {return w.create(new Warehouse.Draft(kind,"测试",List.of(lines)),1);}
    void approve(long id) {w.submit(id);w.approve(id,1);}
    BigDecimal qty(long loc) {return db.queryForObject("SELECT COALESCE(SUM(quantity),0) FROM inventory WHERE location_id=?",BigDecimal.class,loc);}
    @Test void draftDoesNotMoveStockAndApprovalIsIdempotent() {
        long id=draft("INBOUND",line("100"));assertEquals(0,qty(location).signum());
        approve(id);w.approve(id,1);
        assertEquals(0,qty(location).compareTo(new BigDecimal("100")));
        assertEquals(1L,db.queryForObject("SELECT COUNT(*) FROM stock_event",Long.class));
    }
    @Test void onlyDraftCanBeEditedOrDeletedAndCancelledCannotBeSubmitted() {
        long id=draft("INBOUND",line("10"));
        w.updateDraft(id,new Warehouse.Draft("INBOUND","修改",List.of(line("20"))));
        assertEquals(0,qty(location).signum());
        approve(id);assertEquals(0,qty(location).compareTo(new BigDecimal("20")));
        assertThrows(Exception.class,()->w.deleteDraft(id));
        long cancelled=draft("INBOUND",line("1"));w.cancel(cancelled);assertThrows(Exception.class,()->w.submit(cancelled));
        long removed=draft("INBOUND",line("1"));w.deleteDraft(removed);assertThrows(Exception.class,()->w.document(removed));
    }
    @Test void failedSecondLineRollsBackEverything() {
        approve(draft("INBOUND",line("100")));
        long id=draft("ADJUST",line("-20"),line("-200"));w.submit(id);
        assertThrows(Exception.class,()->w.approve(id,1));
        assertEquals(0,qty(location).compareTo(new BigDecimal("100")));
        assertEquals("SUBMITTED",w.document(id).get("status"));
        assertEquals(1L,db.queryForObject("SELECT COUNT(*) FROM stock_event",Long.class));
    }
    @Test void frozenStockCannotLeaveAndDuplicateLinesAreSummed() {
        approve(draft("INBOUND",line("100")));approve(draft("FREEZE",line("80")));
        assertThrows(Exception.class,()->draft("OUTBOUND",line("15"),line("15")));
        assertThrows(Exception.class,()->draft("OUTBOUND",line("21")));
        approve(draft("OUTBOUND",line("20")));
        assertEquals(0,qty(location).compareTo(new BigDecimal("80")));
    }
    @Test void concurrentOutboundCannotOversell() throws Exception {
        approve(draft("INBOUND",line("100")));
        long a=draft("OUTBOUND",line("60")),b=draft("OUTBOUND",line("60"));w.submit(a);w.submit(b);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            List<Future<Boolean>> tasks=new ArrayList<>();
            for(long id:List.of(a,b)) tasks.add(pool.submit(()->{start.await();try{w.approve(id,1);return true;}catch(Exception e){return false;}}));
            start.countDown();int passed=0;for(var task:tasks)if(task.get(15,TimeUnit.SECONDS))passed++;
            assertEquals(1,passed);
        }
        assertEquals(0,qty(location).compareTo(new BigDecimal("40")));
    }
    @Test void moveConservesStockAndExpiry() {
        LocalDate expiry=LocalDate.now().plusDays(5);
        approve(draft("INBOUND",new Warehouse.Line(product,location,null,"B1",new BigDecimal("100"),BigDecimal.ONE,null,expiry)));
        approve(draft("MOVE",new Warehouse.Line(product,location,target,"B1",new BigDecimal("30"),BigDecimal.ONE,null,null)));
        assertEquals(0,qty(location).compareTo(new BigDecimal("70")));assertEquals(0,qty(target).compareTo(new BigDecimal("30")));
        assertEquals(expiry,db.queryForObject("SELECT expiry_date FROM inventory WHERE location_id=?",java.sql.Date.class,target).toLocalDate());
        assertTrue(w.alerts().stream().anyMatch(x->"EXPIRING".equals(x.get("type"))));
    }
    @Test void countIsAbsoluteAndCannotConsumeFrozenStock() {
        approve(draft("INBOUND",line("100")));approve(draft("FREEZE",line("50")));
        long bad=draft("COUNT",line("40"));w.submit(bad);assertThrows(Exception.class,()->w.approve(bad,1));
        approve(draft("UNFREEZE",line("50")));approve(draft("COUNT",line("40")));
        assertEquals(0,qty(location).compareTo(new BigDecimal("40")));
    }
    @Test void categoryCyclesAndReferencedDeletesAreRejected() {
        long a=w.saveMaster("category",null,new Warehouse.Master("A","根",null,Map.of()));
        long b=w.saveMaster("category",null,new Warehouse.Master("B","子",a,Map.of()));
        assertThrows(Exception.class,()->w.saveMaster("category",a,new Warehouse.Master("A","根",b,Map.of())));
        draft("INBOUND",line("1"));assertThrows(Exception.class,()->w.deleteMaster(product));
    }
    @Test void viewerCannotWriteAndLogoutRevokesToken() throws Exception {
        auth.addUser("reader","reader-password-123","VIEWER");String token=auth.login("reader","reader-password-123").get("token").toString();
        mvc.perform(post("/api/documents").header("Authorization","Bearer "+token).contentType("application/json").content("{\"kind\":\"INBOUND\",\"lines\":[{\"productId\":"+product+",\"locationId\":"+location+",\"quantity\":1}]}" )).andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/logout").header("Authorization","Bearer "+token)).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header("Authorization","Bearer "+token)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/inventory")).andExpect(status().isUnauthorized());
    }
    @Test void malformedExcelRollsBackPreviouslyImportedRows() throws Exception {
        String token=auth.login("admin","test-admin-password").get("token").toString();
        byte[] payload;
        try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()) {
            var sheet=book.createSheet();sheet.createRow(0).createCell(0).setCellValue("code");
            var first=sheet.createRow(1);first.createCell(0).setCellValue("IMPORT-OK");first.createCell(1).setCellValue("合法供应商");
            var bad=sheet.createRow(2);bad.createCell(0).setCellValue("IMPORT-BAD");bad.createCell(1).setCellValue("错误属性");bad.createCell(3).setCellValue("{broken");
            book.write(out);payload=out.toByteArray();
        }
        mvc.perform(multipart("/api/masters/supplier/import").file(new MockMultipartFile("file","suppliers.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",payload)).header("Authorization","Bearer "+token)).andExpect(status().isBadRequest());
        assertEquals(0L,db.queryForObject("SELECT COUNT(*) FROM master_record WHERE code='IMPORT-OK'",Long.class));
    }
    @Test void exportIncludesRowsBeyondListPageSize() throws Exception {
        for(int i=0;i<201;i++) w.saveMaster("supplier",null,new Warehouse.Master("S"+i,"供应商"+i,null,Map.of()));
        String token=auth.login("admin","test-admin-password").get("token").toString();
        byte[] file=mvc.perform(get("/api/masters/supplier/export").header("Authorization","Bearer "+token)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try(var book=new XSSFWorkbook(new ByteArrayInputStream(file))) { assertEquals(201,book.getSheetAt(0).getLastRowNum()); }
    }
}
