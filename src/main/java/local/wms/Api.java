package local.wms;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.io.*;
import java.util.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class Api {
    private final Auth auth; private final Warehouse warehouse; private final JdbcTemplate db; private final Permissions permissions;
    private final org.springframework.context.ConfigurableApplicationContext context;
    private final String localShutdownToken;
    private final DocumentRequests requests;
    public Api(Auth auth,Warehouse warehouse,JdbcTemplate db,Permissions permissions,org.springframework.context.ConfigurableApplicationContext context,
               @org.springframework.beans.factory.annotation.Value("${LOCAL_SHUTDOWN_TOKEN:}") String localShutdownToken,DocumentRequests requests) {this.auth=auth;this.warehouse=warehouse;this.db=db;this.permissions=permissions;this.context=context;this.localShutdownToken=localShutdownToken;this.requests=requests;}
    public record Login(String username,String password) {}
    public record NewUser(@jakarta.validation.constraints.NotBlank String username,@jakarta.validation.constraints.NotBlank String password,@jakarta.validation.constraints.NotBlank String role) {}
    @GetMapping("/health") public Map<String,String> health() {
        try {db.queryForObject("SELECT 1",Integer.class);return Map.of("status","ok","database","ok");}
        catch(org.springframework.dao.DataAccessException e) {throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Database is not ready");}
    }
    @PostMapping("/internal/shutdown") public Map<String,String> localShutdown(@RequestHeader(value="X-Local-Shutdown",required=false) String token) {
        if(localShutdownToken.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if(token==null || !java.security.MessageDigest.isEqual(localShutdownToken.getBytes(java.nio.charset.StandardCharsets.UTF_8),token.getBytes(java.nio.charset.StandardCharsets.UTF_8)))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        Thread.ofPlatform().start(()->{try{Thread.sleep(150);}catch(InterruptedException ignored){}org.springframework.boot.SpringApplication.exit(context,()->0);System.exit(0);});
        return Map.of("status","stopping");
    }
    @PostMapping("/auth/login") public Map<String,Object> login(@RequestBody Login l) {
        if(l.username()==null || l.password()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Credentials required");
        return auth.login(l.username(),l.password());
    }
    @GetMapping("/auth/me") public Auth.User me(HttpServletRequest r) { return auth.require(r); }
    @PostMapping("/auth/logout") public void logout(HttpServletRequest r) {auth.logout(auth.require(r));}
    @GetMapping("/auth/menus") public List<Map<String,Object>> menus(HttpServletRequest r) {return permissions.menus(auth.require(r).role());}
    @GetMapping("/users") public List<Map<String,Object>> users(HttpServletRequest r) {auth.permission(r,"users.manage");return db.queryForList("SELECT id,username,role FROM app_user ORDER BY id");}
    @PostMapping("/users") public void user(HttpServletRequest r,@Valid @RequestBody NewUser u) {var actor=auth.permission(r,"users.manage");if(u.role().equals("ADMIN")&&!actor.role().equals("ADMIN"))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"ADMIN assignment is protected");auth.addUser(u.username(),u.password(),u.role());}
    public record Assignment(@jakarta.validation.constraints.NotBlank String role) {}
    @PutMapping("/users/{id}/role") public void assign(HttpServletRequest r,@PathVariable long id,@Valid @RequestBody Assignment body) {
        var actor=auth.permission(r,"users.manage");
        var rows=db.queryForList("SELECT role FROM app_user WHERE id=?",id);
        if(!actor.role().equals("ADMIN") && (body.role().equals("ADMIN") || (!rows.isEmpty()&&rows.getFirst().get("role").equals("ADMIN"))))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"ADMIN assignment is protected");
        auth.assignRole(id,body.role());
    }
    @GetMapping("/role-options") public List<Map<String,Object>> roleOptions(HttpServletRequest r) {auth.permission(r,"users.manage");return db.queryForList("SELECT code,name FROM app_role WHERE active=TRUE ORDER BY code");}
    @GetMapping("/roles") public Map<String,Object> roles(HttpServletRequest r) {auth.permission(r,"roles.manage");return Map.of("items",permissions.roles(),"catalog",Permissions.CATALOG);}
    @PostMapping("/roles") public void role(HttpServletRequest r,@Valid @RequestBody Permissions.Role body) {auth.permission(r,"roles.manage");permissions.saveRole(body,true);}
    @PutMapping("/roles/{code}") public void role(HttpServletRequest r,@PathVariable String code,@Valid @RequestBody Permissions.Role body) {auth.permission(r,"roles.manage");if(!code.equals(body.code()))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Role code mismatch");permissions.saveRole(body,false);}
    @DeleteMapping("/roles/{code}") public void deleteRole(HttpServletRequest r,@PathVariable String code) {auth.permission(r,"roles.manage");permissions.deleteRole(code);}
    @GetMapping("/menus") public Map<String,Object> allMenus(HttpServletRequest r) {auth.permission(r,"menus.manage");return Map.of("items",permissions.allMenus(),"catalog",Permissions.CATALOG);}
    @PutMapping("/menus/{id}") public void menu(HttpServletRequest r,@PathVariable String id,@Valid @RequestBody Permissions.Menu body) {auth.permission(r,"menus.manage");permissions.saveMenu(id,body);}
    @GetMapping("/masters/{kind}") public Map<String,Object> masters(HttpServletRequest r,@PathVariable String kind,@RequestParam(defaultValue="") String q,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="50") int size) {
        auth.permission(r,"masters.read");return warehouse.masters(kind,q,page,size);
    }
    @GetMapping("/master/{id}") public Map<String,Object> master(HttpServletRequest r,@PathVariable long id) {auth.permission(r,"masters.read");return warehouse.master(id);}
    @PostMapping("/masters/{kind}") public Map<String,Long> createMaster(HttpServletRequest r,@PathVariable String kind,@Valid @RequestBody Warehouse.Master b) {
        auth.permission(r,"masters.write");return Map.of("id",warehouse.saveMaster(kind,null,b));
    }
    @PutMapping("/masters/{kind}/{id}") public void updateMaster(HttpServletRequest r,@PathVariable String kind,@PathVariable long id,@Valid @RequestBody Warehouse.Master b) {
        auth.permission(r,"masters.write");warehouse.saveMaster(kind,id,b);
    }
    @DeleteMapping("/master/{id}") public void deleteMaster(HttpServletRequest r,@PathVariable long id) {auth.permission(r,"masters.write");warehouse.deleteMaster(id);}
    @GetMapping("/masters/{kind}/export") public ResponseEntity<byte[]> export(HttpServletRequest r,@PathVariable String kind) throws IOException {
        auth.permission(r,"masters.read");var rows=warehouse.exportMasters(kind);
        try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()) {
            var sheet=book.createSheet("masters");var header=sheet.createRow(0);String[] keys={"code","name","parent_id","properties"};
            for(int i=0;i<keys.length;i++) header.createCell(i).setCellValue(keys[i]);
            int row=1;
            for(var item:(List<?>)rows) {var values=(Map<?,?>)item;var cells=sheet.createRow(row++);for(int i=0;i<keys.length;i++) cells.createCell(i).setCellValue(Objects.toString(values.get(keys[i]),""));}
            book.write(out);return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\""+kind+".xlsx\"").contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")).body(out.toByteArray());
        }
    }
    @PostMapping("/masters/{kind}/import") @Transactional(rollbackFor=Exception.class)
    public Map<String,Integer> importXlsx(HttpServletRequest r,@PathVariable String kind,@RequestParam MultipartFile file) throws Exception {
        auth.permission(r,"masters.write");int count=0;
        try(var book=WorkbookFactory.create(file.getInputStream())) {
            var sheet=book.getSheetAt(0);if(sheet.getLastRowNum()>1000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"At most 1000 import rows");
            DataFormatter format=new DataFormatter();
            for(int i=1;i<=sheet.getLastRowNum();i++) {
                Row row=sheet.getRow(i);if(row==null) continue;
                String code=format.formatCellValue(row.getCell(0)).trim(),name=format.formatCellValue(row.getCell(1)).trim();
                if(code.isBlank() && name.isBlank()) continue;
                if(code.isBlank() || name.isBlank() || code.length()>80 || name.length()>200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid import row "+(i+1));
                String parent=format.formatCellValue(row.getCell(2)).trim(),properties=format.formatCellValue(row.getCell(3)).trim();
                Map<String,Object> data=properties.isEmpty()?Map.of():new com.fasterxml.jackson.databind.ObjectMapper().readValue(properties,new com.fasterxml.jackson.core.type.TypeReference<>(){});
                warehouse.saveMaster(kind,null,new Warehouse.Master(code,name,parent.isEmpty()?null:Long.valueOf(parent),data));count++;
            }
        }
        return Map.of("imported",count);
    }
    @GetMapping("/inventory") public List<Map<String,Object>> inventory(HttpServletRequest r,@RequestParam(defaultValue="") String q) {auth.permission(r,"inventory.read");return warehouse.inventory(q);}
    @GetMapping("/events") public List<Map<String,Object>> events(HttpServletRequest r) {auth.permission(r,"inventory.read");return warehouse.events();}
    @GetMapping("/alerts") public List<Map<String,Object>> alerts(HttpServletRequest r) {auth.permission(r,"alerts.read");return warehouse.alerts();}
    @GetMapping("/dashboard") public Map<String,Object> dashboard(HttpServletRequest r,@RequestParam(defaultValue="7") int days) {auth.permission(r,"dashboard.read");return warehouse.dashboard(days);}
    @GetMapping("/documents") public List<Map<String,Object>> docs(HttpServletRequest r,@RequestParam(defaultValue="") String kind,@RequestParam(defaultValue="") String status) {auth.permission(r,"documents.read");return warehouse.documents(kind,status);}
    @GetMapping("/documents/search") public Map<String,Object> searchDocs(HttpServletRequest r,
        @RequestParam(defaultValue="") String kind,@RequestParam(defaultValue="") String status,@RequestParam(defaultValue="") String q,
        @RequestParam(required=false) Long warehouseId,@RequestParam(required=false) Long partnerId,@RequestParam(defaultValue="") String businessType,
        @RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
        @RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to,
        @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        auth.permission(r,"documents.read");return warehouse.documentPage(kind,status,q,warehouseId,partnerId,businessType,from,to,page,size);
    }
    @GetMapping("/documents/{id}") public Map<String,Object> doc(HttpServletRequest r,@PathVariable long id) {auth.permission(r,"documents.read");return warehouse.document(id);}
    @PostMapping("/documents") public Map<String,Long> draft(HttpServletRequest r,@Valid @RequestBody Warehouse.Draft draft,@RequestHeader(value="Idempotency-Key",required=false) String key) {var user=auth.permission(r,"documents.write");return Map.of("id",requests.create(draft,user.id(),key));}
    @PutMapping("/documents/{id}") public void editDraft(HttpServletRequest r,@PathVariable long id,@Valid @RequestBody Warehouse.Draft draft) {auth.permission(r,"documents.write");warehouse.updateDraft(id,draft);}
    @DeleteMapping("/documents/{id}") public void deleteDraft(HttpServletRequest r,@PathVariable long id) {auth.permission(r,"documents.write");warehouse.deleteDraft(id);}
    @PostMapping("/documents/{id}/cancel") public void cancel(HttpServletRequest r,@PathVariable long id) {auth.permission(r,"documents.write");warehouse.cancel(id);}
    @PostMapping("/documents/{id}/submit") public void submit(HttpServletRequest r,@PathVariable long id) {auth.permission(r,"documents.write");warehouse.submit(id);}
    @PostMapping("/documents/{id}/approve") public void approve(HttpServletRequest r,@PathVariable long id) {var user=auth.permission(r,"documents.approve");warehouse.approve(id,user.id());}
    @PostMapping("/documents/{id}/reject") public void reject(HttpServletRequest r,@PathVariable long id) {auth.permission(r,"documents.approve");warehouse.reject(id);}
}
