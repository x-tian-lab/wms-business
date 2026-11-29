package local.wms;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.*;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.xml.sax.InputSource;
import org.xml.sax.XMLReader;

@RestController
@RequestMapping("/api")
public class Api {
    private static final int MAX_IMPORT_ROWS = 1000;

    private final Auth auth;
    private final Warehouse warehouse;
    private final JdbcTemplate db;
    private final Permissions permissions;
    private final ConfigurableApplicationContext context;
    private final String localShutdownToken;
    private final DocumentRequests requests;
    private final ObjectMapper json;
    private final TxRetry txRetry;

    public Api(
        Auth auth,
        Warehouse warehouse,
        JdbcTemplate db,
        Permissions permissions,
        ConfigurableApplicationContext context,
        @Value("${LOCAL_SHUTDOWN_TOKEN:}") String localShutdownToken,
        DocumentRequests requests,
        ObjectMapper json,
        TxRetry txRetry
    ) {
        this.auth = auth;
        this.warehouse = warehouse;
        this.db = db;
        this.permissions = permissions;
        this.context = context;
        this.localShutdownToken = localShutdownToken;
        this.requests = requests;
        this.json = json;
        this.txRetry = txRetry;
    }

    public record Login(String username, String password) {}

    public record NewUser(
        @NotBlank String username,
        @NotBlank String password,
        @NotBlank @Pattern(regexp = Permissions.ROLE_CODE_REGEX) String role
    ) {}

    public record Assignment(@NotBlank @Pattern(regexp = Permissions.ROLE_CODE_REGEX) String role) {}

    @GetMapping("/health")
    public Map<String, String> health() {
        try {
            db.queryForObject("SELECT 1", Integer.class);
            return Map.of("status", "ok", "database", "ok");
        } catch (DataAccessException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Database is not ready");
        }
    }

    @PostMapping("/internal/shutdown")
    public Map<String, String> localShutdown(@RequestHeader(value = "X-Local-Shutdown", required = false) String token) {
        if (localShutdownToken.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (token == null || !MessageDigest.isEqual(
            localShutdownToken.getBytes(StandardCharsets.UTF_8),
            token.getBytes(StandardCharsets.UTF_8)
        )) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Thread.ofPlatform().start(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
            }
            SpringApplication.exit(context, () -> 0);
            System.exit(0);
        });
        return Map.of("status", "stopping");
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@RequestBody Login l) {
        if (l.username() == null || l.password() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Credentials required");
        }
        return auth.login(l.username(), l.password());
    }

    @GetMapping("/auth/me")
    public Auth.User me(HttpServletRequest r) {
        return auth.require(r);
    }

    @PostMapping("/auth/logout")
    public void logout(HttpServletRequest r) {
        auth.logout(auth.require(r));
    }

    @GetMapping("/auth/menus")
    public List<Map<String, Object>> menus(HttpServletRequest r) {
        return permissions.menus(auth.require(r).role());
    }

    @GetMapping("/users")
    public List<Map<String, Object>> users(HttpServletRequest r) {
        auth.permission(r, "users.manage");
        return db.queryForList("SELECT id,username,role FROM app_user ORDER BY id");
    }

    @PostMapping("/users")
    public void user(HttpServletRequest r, @Valid @RequestBody NewUser u) {
        var actor = auth.permission(r, "users.manage");
        auth.addUser(actor, u.username(), u.password(), u.role());
    }

    @PutMapping("/users/{id}/role")
    public void assign(HttpServletRequest r, @PathVariable long id, @Valid @RequestBody Assignment body) {
        var actor = auth.permission(r, "users.manage");
        auth.assignRole(actor, id, body.role());
    }

    @GetMapping("/role-options")
    public List<Map<String, Object>> roleOptions(HttpServletRequest r) {
        var actor = auth.permission(r, "users.manage");
        var all = db.queryForList("SELECT code,name FROM app_role WHERE active=TRUE ORDER BY code");
        if ("ADMIN".equalsIgnoreCase(actor.role())) {
            return all;
        }
        Set<String> actorPerms = new HashSet<>(actor.permissions());
        return all.stream()
            .filter(row -> {
                String code = row.get("code").toString();
                return !"ADMIN".equalsIgnoreCase(code) && actorPerms.containsAll(permissions.forRole(code));
            })
            .toList();
    }

    @GetMapping("/roles")
    public Map<String, Object> roles(HttpServletRequest r) {
        auth.permission(r, "roles.manage");
        return Map.of("items", permissions.roles(), "catalog", Permissions.CATALOG);
    }

    @PostMapping("/roles")
    public void role(HttpServletRequest r, @Valid @RequestBody Permissions.Role body) {
        var actor = auth.permission(r, "roles.manage");
        permissions.saveRole(actor, body, true);
    }

    @PutMapping("/roles/{code}")
    public void role(HttpServletRequest r, @PathVariable String code, @Valid @RequestBody Permissions.Role body) {
        var actor = auth.permission(r, "roles.manage");
        if (!code.equals(body.code())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Role code mismatch");
        }
        permissions.saveRole(actor, body, false);
    }

    @DeleteMapping("/roles/{code}")
    public void deleteRole(HttpServletRequest r, @PathVariable String code) {
        var actor = auth.permission(r, "roles.manage");
        permissions.deleteRole(actor, code);
    }

    @GetMapping("/menus")
    public Map<String, Object> allMenus(HttpServletRequest r) {
        auth.permission(r, "menus.manage");
        return Map.of("items", permissions.allMenus(), "catalog", Permissions.CATALOG);
    }

    @PutMapping("/menus/{id}")
    public void menu(HttpServletRequest r, @PathVariable String id, @Valid @RequestBody Permissions.Menu body) {
        auth.permission(r, "menus.manage");
        permissions.saveMenu(id, body);
    }

    @GetMapping("/masters/{kind}")
    public Map<String, Object> masters(
        HttpServletRequest r,
        @PathVariable String kind,
        @RequestParam(defaultValue = "") String q,
        @RequestParam(defaultValue = "1") int page,
        @RequestParam(defaultValue = "50") int size
    ) {
        auth.permission(r, "masters.read");
        return warehouse.masters(kind, q, page, size);
    }

    @GetMapping("/master/{id}")
    public Map<String, Object> master(HttpServletRequest r, @PathVariable long id) {
        auth.permission(r, "masters.read");
        return warehouse.master(id);
    }

    @PostMapping("/masters/{kind}")
    public Map<String, Long> createMaster(HttpServletRequest r, @PathVariable String kind, @Valid @RequestBody Warehouse.Master b) {
        auth.permission(r, "masters.write");
        return Map.of("id", warehouse.saveMaster(kind, null, b));
    }

    @PutMapping("/masters/{kind}/{id}")
    public void updateMaster(HttpServletRequest r, @PathVariable String kind, @PathVariable long id, @Valid @RequestBody Warehouse.Master b) {
        auth.permission(r, "masters.write");
        warehouse.saveMaster(kind, id, b);
    }

    @DeleteMapping("/master/{id}")
    public void deleteMaster(HttpServletRequest r, @PathVariable long id) {
        auth.permission(r, "masters.write");
        warehouse.deleteMaster(id);
    }

    @GetMapping("/masters/{kind}/export")
    public ResponseEntity<byte[]> export(HttpServletRequest r, @PathVariable String kind) throws IOException {
        auth.permission(r, "masters.read");
        var rows = warehouse.exportMasters(kind);
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("masters");
            var header = sheet.createRow(0);
            String[] keys = {"code", "name", "parent_id", "properties"};
            for (int i = 0; i < keys.length; i++) {
                header.createCell(i).setCellValue(keys[i]);
            }
            int row = 1;
            for (var item : rows) {
                var cells = sheet.createRow(row++);
                for (int i = 0; i < keys.length; i++) {
                    cells.createCell(i).setCellValue(Objects.toString(item.get(keys[i]), ""));
                }
            }
            book.write(out);
            return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + kind + ".xlsx\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(out.toByteArray());
        }
    }

    @PostMapping("/masters/{kind}/import")
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Integer> importXlsx(
        HttpServletRequest r,
        @PathVariable String kind,
        @RequestParam MultipartFile file
    ) throws Exception {
        auth.permission(r, "masters.write");
        if (!Warehouse.MASTER_KINDS.contains(kind)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown master kind");
        }
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Empty upload file");
        }
        // Harden ZIP inflation limits and parse via SAX streaming to prevent Zip-bomb DOM OOM.
        ZipSecureFile.setMinInflateRatio(0.05);
        ZipSecureFile.setMaxEntrySize(10L * 1024 * 1024);
        ZipSecureFile.setMaxTextSize(2L * 1024 * 1024);

        final int[] count = {0};
        try (InputStream raw = file.getInputStream(); OPCPackage pkg = OPCPackage.open(raw)) {
            ReadOnlySharedStringsTable strings = new ReadOnlySharedStringsTable(pkg);
            XSSFReader reader = new XSSFReader(pkg);
            StylesTable styles = reader.getStylesTable();
            XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
            if (!sheets.hasNext()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Workbook contains no sheets");
            }
            try (InputStream sheetStream = sheets.next()) {
                XMLReader parser = XMLHelper.newXMLReader();
                parser.setContentHandler(new XSSFSheetXMLHandler(
                    styles,
                    null,
                    strings,
                    new XSSFSheetXMLHandler.SheetContentsHandler() {
                        private final String[] cells = new String[4];
                        private int nextCol = 0;

                        @Override
                        public void startRow(int rowNum) {
                            if (rowNum > MAX_IMPORT_ROWS) {
                                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At most 1000 import rows");
                            }
                            Arrays.fill(cells, "");
                            nextCol = 0;
                        }

                        @Override
                        public void cell(String cellReference, String formattedValue, XSSFComment comment) {
                            int col = cellReference == null ? nextCol : new CellReference(cellReference).getCol();
                            nextCol = col + 1;
                            if (col >= 0 && col < cells.length) {
                                cells[col] = formattedValue == null ? "" : formattedValue.trim();
                            }
                        }

                        @Override
                        public void endRow(int rowNum) {
                            if (rowNum == 0) {
                                return;
                            }
                            String code = cells[0];
                            String name = cells[1];
                            if (code.isBlank() && name.isBlank()) {
                                return;
                            }
                            if (code.isBlank() || name.isBlank() || code.length() > 80 || name.length() > 200) {
                                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid import row " + (rowNum + 1));
                            }
                            String parent = cells[2];
                            String properties = cells[3];
                            Map<String, Object> data;
                            try {
                                data = properties.isEmpty()
                                    ? Map.of()
                                    : json.readValue(properties, new TypeReference<>() {});
                            } catch (Exception e) {
                                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid properties JSON at row " + (rowNum + 1));
                            }
                            Long parentId;
                            try {
                                parentId = parent.isEmpty() ? null : Long.valueOf(parent);
                            } catch (NumberFormatException e) {
                                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid parentId at row " + (rowNum + 1));
                            }
                            warehouse.saveMaster(kind, null, new Warehouse.Master(code, name, parentId, data));
                            count[0]++;
                        }
                    },
                    new DataFormatter(),
                    false
                ));
                parser.parse(new InputSource(sheetStream));
            }
        }
        return Map.of("imported", count[0]);
    }

    @GetMapping("/inventory")
    public List<Map<String, Object>> inventory(HttpServletRequest r, @RequestParam(defaultValue = "") String q) {
        auth.permission(r, "inventory.read");
        return warehouse.inventory(q);
    }

    @GetMapping("/events")
    public List<Map<String, Object>> events(HttpServletRequest r) {
        auth.permission(r, "inventory.read");
        return warehouse.events();
    }

    @GetMapping("/alerts")
    public List<Map<String, Object>> alerts(HttpServletRequest r) {
        auth.permission(r, "alerts.read");
        return warehouse.alerts();
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard(HttpServletRequest r, @RequestParam(defaultValue = "7") int days) {
        var actor = auth.permission(r, "dashboard.read");
        boolean includeAlerts = actor.permissions().contains("alerts.read");
        boolean includeInventory = actor.permissions().contains("inventory.read");
        return warehouse.dashboard(days, includeAlerts, includeInventory);
    }

    @GetMapping("/documents")
    public List<Map<String, Object>> docs(
        HttpServletRequest r,
        @RequestParam(defaultValue = "") String kind,
        @RequestParam(defaultValue = "") String status
    ) {
        auth.permission(r, "documents.read");
        return warehouse.documents(kind, status);
    }

    @GetMapping("/documents/search")
    public Map<String, Object> searchDocs(
        HttpServletRequest r,
        @RequestParam(defaultValue = "") String kind,
        @RequestParam(defaultValue = "") String status,
        @RequestParam(defaultValue = "") String q,
        @RequestParam(required = false) Long warehouseId,
        @RequestParam(required = false) Long partnerId,
        @RequestParam(defaultValue = "") String businessType,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
        @RequestParam(defaultValue = "1") int page,
        @RequestParam(defaultValue = "20") int size
    ) {
        auth.permission(r, "documents.read");
        return warehouse.documentPage(kind, status, q, warehouseId, partnerId, businessType, from, to, page, size);
    }

    @GetMapping("/documents/{id}")
    public Map<String, Object> doc(HttpServletRequest r, @PathVariable long id) {
        auth.permission(r, "documents.read");
        return warehouse.document(id);
    }

    @PostMapping("/documents")
    public Map<String, Object> draft(
        HttpServletRequest r,
        @Valid @RequestBody Warehouse.Draft draft,
        @RequestHeader(value = "Idempotency-Key", required = false) String key
    ) {
        var user = auth.permission(r, "documents.write");
        return txRetry.run(() -> requests.createWithStatus(draft, user.id(), key));
    }

    @PutMapping("/documents/{id}")
    public void editDraft(HttpServletRequest r, @PathVariable long id, @Valid @RequestBody Warehouse.Draft draft) {
        auth.permission(r, "documents.write");
        warehouse.updateDraft(id, draft);
    }

    @DeleteMapping("/documents/{id}")
    public void deleteDraft(HttpServletRequest r, @PathVariable long id) {
        auth.permission(r, "documents.write");
        warehouse.deleteDraft(id);
    }

    @PostMapping("/documents/{id}/cancel")
    public void cancel(HttpServletRequest r, @PathVariable long id) {
        auth.permission(r, "documents.write");
        warehouse.cancel(id);
    }

    @PostMapping("/documents/{id}/submit")
    public void submit(HttpServletRequest r, @PathVariable long id) {
        auth.permission(r, "documents.write");
        warehouse.submit(id);
    }

    @PostMapping("/documents/{id}/approve")
    public void approve(HttpServletRequest r, @PathVariable long id) {
        var user = auth.permission(r, "documents.approve");
        txRetry.runVoid(() -> warehouse.approve(id, user.id()));
    }

    @PostMapping("/documents/{id}/reject")
    public void reject(HttpServletRequest r, @PathVariable long id) {
        auth.permission(r, "documents.approve");
        warehouse.reject(id);
    }
}
