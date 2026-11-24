package local.wms;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:tests;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1}","wms.jwt-secret=test-secret-at-least-thirty-two-characters","wms.admin-password=test-admin-password"})
@AutoConfigureMockMvc
class WorkflowExpansionTest {
    @Autowired Warehouse w;
    @Autowired JdbcTemplate db;
    @Autowired Auth auth;
    @Autowired Permissions permissions;
    @Autowired SchemaUpgrade upgrade;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    long wh,loc,otherWarehouse,otherLocation,product,supplier,customer;
    @BeforeEach void reset() {
        for(String t:List.of("stock_event","document_line","warehouse_document","inventory","master_record","revoked_token")) db.update("DELETE FROM "+t);
        db.update("DELETE FROM app_user WHERE username<>'admin'");
        db.update("DELETE FROM role_permission WHERE role_code IN ('CUSTOM','NO_AGENT')");
        db.update("DELETE FROM app_role WHERE code IN ('CUSTOM','NO_AGENT')");
        wh=master("warehouse","W",null);long zone=master("zone","Z",wh);loc=master("location","L",zone);
        otherWarehouse=master("warehouse","W2",null);long otherZone=master("zone","Z2",otherWarehouse);otherLocation=master("location","L2",otherZone);
        product=master("product","P",null);supplier=master("supplier","S",null);customer=master("customer","C",null);
    }
    long master(String kind,String code,Long parent) {return w.saveMaster(kind,null,new Warehouse.Master(code,code,parent,Map.of()));}
    Warehouse.Line line(long location) {return new Warehouse.Line(product,location,null,"B",new BigDecimal("10"),BigDecimal.ONE,null,null);}
    Warehouse.Draft purchase(Long partner,long warehouse,long location) {return new Warehouse.Draft("INBOUND","采购",List.of(line(location)),partner,warehouse,"PURCHASE");}
    String admin() {return auth.login("admin","test-admin-password").get("token").toString();}
    @Test void typedPartnersAndWarehouseAreValidatedOnCreateAndEdit() {
        assertThrows(Exception.class,()->w.create(purchase(null,wh,loc),1));
        assertThrows(Exception.class,()->w.create(purchase(customer,wh,loc),1));
        assertThrows(Exception.class,()->w.create(purchase(supplier,otherWarehouse,loc),1));
        long id=w.create(purchase(supplier,wh,loc),1);
        assertEquals(supplier,((Number)w.document(id).get("partner_id")).longValue());
        assertThrows(Exception.class,()->w.updateDraft(id,purchase(supplier,wh,otherLocation)));
        assertEquals(wh,((Number)w.document(id).get("warehouse_id")).longValue());
        assertThrows(Exception.class,()->w.deleteMaster(supplier));
        assertThrows(Exception.class,()->w.deleteMaster(wh));
    }
    @Test void filtersCombineAndEndDateIncludesEntireDay() throws Exception {
        long a=w.create(purchase(supplier,wh,loc),1),b=w.create(purchase(supplier,otherWarehouse,otherLocation),1);
        db.update("UPDATE warehouse_document SET created_at='2026-11-20 23:59:59' WHERE id=?",a);
        db.update("UPDATE warehouse_document SET created_at='2026-11-21 00:00:00' WHERE id=?",b);
        var page=w.documentPage("INBOUND","DRAFT","RK",wh,supplier,"PURCHASE",LocalDate.parse("2026-11-20"),LocalDate.parse("2026-11-20"),1,20);
        assertEquals(1L,page.get("total"));assertEquals(a,((Number)((Map<?,?>)((List<?>)page.get("items")).getFirst()).get("id")).longValue());
        assertEquals(0L,w.documentPage("INBOUND","DRAFT","",otherWarehouse,supplier,"PURCHASE",LocalDate.parse("2026-11-20"),LocalDate.parse("2026-11-20"),1,20).get("total"));
        mvc.perform(get("/api/documents/search").header("Authorization","Bearer "+admin()).param("from","2026-11-22").param("to","2026-11-20")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/documents/search").header("Authorization","Bearer "+admin()).param("warehouseId",Long.toString(wh)).param("partnerId",Long.toString(supplier)).param("businessType","PURCHASE").param("from","2026-11-20").param("to","2026-11-20")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    }
    @Test void permissionRevocationChangesExistingTokenAndDisabledRoleCannotLogin() throws Exception {
        permissions.saveRole(new Permissions.Role("CUSTOM","库存查询",true,Set.of("inventory.read","agent.use")),true);
        auth.addUser("custom","custom-password-123","CUSTOM");String token=auth.login("custom","custom-password-123").get("token").toString();
        mvc.perform(get("/api/inventory").header("Authorization","Bearer "+token)).andExpect(status().isOk());
        mvc.perform(get("/api/roles").header("Authorization","Bearer "+token)).andExpect(status().isForbidden());
        mvc.perform(get("/api/auth/menus").header("Authorization","Bearer "+token)).andExpect(jsonPath("$.length()").value(2));
        permissions.saveRole(new Permissions.Role("CUSTOM","撤销库存权限",true,Set.of("agent.use")),false);
        mvc.perform(get("/api/inventory").header("Authorization","Bearer "+token)).andExpect(status().isForbidden());
        mvc.perform(get("/api/auth/menus").header("Authorization","Bearer "+token)).andExpect(jsonPath("$[0].id").value("agent"));
        permissions.saveRole(new Permissions.Role("CUSTOM","停用",false,Set.of()),false);
        mvc.perform(get("/api/auth/me").header("Authorization","Bearer "+token)).andExpect(status().isUnauthorized());
        assertThrows(Exception.class,()->auth.login("custom","custom-password-123"));
    }
    @Test void auditorCanApproveButCannotCreateAndLastAdminIsProtected() throws Exception {
        long id=w.create(purchase(supplier,wh,loc),1);w.submit(id);
        auth.addUser("auditor","auditor-password-123","AUDITOR");String token=auth.login("auditor","auditor-password-123").get("token").toString();
        mvc.perform(post("/api/documents/"+id+"/approve").header("Authorization","Bearer "+token)).andExpect(status().isOk());
        mvc.perform(post("/api/documents").header("Authorization","Bearer "+token).contentType("application/json").content(json.writeValueAsString(purchase(supplier,wh,loc)))).andExpect(status().isForbidden());
        long adminId=db.queryForObject("SELECT id FROM app_user WHERE username='admin'",Long.class);
        assertThrows(Exception.class,()->auth.assignRole(adminId,"VIEWER"));
        assertThrows(Exception.class,()->permissions.saveRole(new Permissions.Role("ADMIN","改权限",false,Set.of()),false));
        assertThrows(Exception.class,()->permissions.deleteRole("ADMIN"));
    }
    @Test void upgradePreservesOldDocumentsAndIsRepeatable() throws Exception {
        long id=w.create(purchase(supplier,wh,loc),1);w.submit(id);w.approve(id,1);
        for(String column:List.of("partner_id","warehouse_id","business_type"))db.execute("ALTER TABLE warehouse_document DROP COLUMN "+column);
        upgrade.upgrade();upgrade.upgrade();
        assertEquals("APPROVED",w.document(id).get("status"));
        assertEquals(wh,((Number)w.document(id).get("warehouse_id")).longValue());
        assertEquals("OTHER",w.document(id).get("business_type"));
        assertEquals(0,new BigDecimal("10").compareTo(db.queryForObject("SELECT quantity FROM inventory WHERE location_id=?",BigDecimal.class,loc)));
    }
    @Test void dashboardAggregatesStockEventsUsingPortableDateAlias() throws Exception {
        long id=w.create(purchase(supplier,wh,loc),1);w.submit(id);w.approve(id,1);
        mvc.perform(get("/api/dashboard").header("Authorization","Bearer "+admin()).param("days","7"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.inventoryRows").value(1)).andExpect(jsonPath("$.trend[0].inbound").value(10)).andExpect(jsonPath("$.trend[0].day").exists());
        mvc.perform(get("/api/dashboard").header("Authorization","Bearer "+admin()).param("days","8")).andExpect(status().isBadRequest());
    }
}
