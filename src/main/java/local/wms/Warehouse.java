package local.wms;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Warehouse {
    public static final Set<String> MASTER_KINDS = Set.of(
        "supplier", "customer", "category", "product", "warehouse", "zone", "location"
    );
    public static final Set<String> DOC_KINDS = Set.of(
        "INBOUND", "OUTBOUND", "MOVE", "ADJUST", "COUNT", "FREEZE", "UNFREEZE"
    );

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final StockLocks locks;

    public Warehouse(JdbcTemplate db, ObjectMapper json, SchemaUpgrade upgrade, StockLocks locks) {
        this.db = db;
        this.json = json;
        this.locks = locks;
    }

    public record Master(
        @NotBlank @Size(max = 80) String code,
        @NotBlank @Size(max = 200) String name,
        Long parentId,
        Map<String, Object> properties
    ) {}

    public record Line(
        @Positive long productId,
        @Positive long locationId,
        Long targetLocationId,
        @Size(max = 80) String batch,
        @NotNull @Digits(integer = 15, fraction = 3) BigDecimal quantity,
        @PositiveOrZero @Digits(integer = 14, fraction = 4) BigDecimal unitPrice,
        LocalDate productionDate,
        LocalDate expiryDate
    ) {}

    public record Draft(
        @NotBlank String kind,
        @Size(max = 1000) String note,
        @NotEmpty @Size(max = 200) List<@Valid Line> lines,
        Long partnerId,
        Long warehouseId,
        @Size(max = 30) String businessType
    ) {
        public Draft(String kind, String note, List<Line> lines) {
            this(kind, note, lines, null, null, null);
        }

        public String subtype() {
            return businessType == null || businessType.isBlank() ? "OTHER" : businessType;
        }
    }

    private void check(boolean ok, String message) {
        if (!ok) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
    }

    private static String likeTerm(String q) {
        if (q == null || q.isEmpty()) {
            return "%";
        }
        String escaped = q.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return "%" + escaped + "%";
    }

    private static LocalDate utcToday() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private static BigDecimal parseDecimalProp(Map<String, Object> props, String key, BigDecimal fallback, boolean strict) {
        Object raw = props == null ? null : props.get(key);
        if (raw == null || (raw instanceof String s && s.isBlank())) {
            return fallback;
        }
        if (raw instanceof Number || raw instanceof String) {
            try {
                return new BigDecimal(raw.toString().trim());
            } catch (NumberFormatException e) {
                if (strict) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid numeric product properties");
                }
                return fallback;
            }
        }
        if (strict) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid numeric product properties");
        }
        return fallback;
    }

    private static int parseIntProp(Map<String, Object> props, String key, int fallback, boolean strict) {
        Object raw = props == null ? null : props.get(key);
        if (raw == null || (raw instanceof String s && s.isBlank())) {
            return fallback;
        }
        if (raw instanceof Integer i) {
            return i;
        }
        if (raw instanceof Number n) {
            BigDecimal bd = new BigDecimal(n.toString());
            try {
                return bd.intValueExact();
            } catch (ArithmeticException e) {
                if (strict) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid numeric product properties");
                }
                return fallback;
            }
        }
        if (raw instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                if (strict) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid numeric product properties");
                }
                return fallback;
            }
        }
        if (strict) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid numeric product properties");
        }
        return fallback;
    }

    private Map<String, Object> one(String sql, Object... args) {
        var rows = db.queryForList(sql, args);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Record not found");
        }
        return rows.getFirst();
    }

    private long insert(String sql, Object... args) {
        var key = new GeneratedKeyHolder();
        db.update(c -> {
            PreparedStatement s = c.prepareStatement(sql, new String[]{"id"});
            for (int i = 0; i < args.length; i++) {
                s.setObject(i + 1, args[i]);
            }
            return s;
        }, key);
        return Objects.requireNonNull(key.getKey()).longValue();
    }

    public Map<String, Object> master(long id) {
        return one("SELECT * FROM master_record WHERE id=? AND active=TRUE", id);
    }

    private Map<String, Object> lockMaster(long id) {
        return one("SELECT * FROM master_record WHERE id=? AND active=TRUE FOR UPDATE", id);
    }

    public Map<String, Object> props(Map<String, Object> row) {
        try {
            Object raw = row.get("properties");
            if (raw == null || raw.toString().isBlank()) {
                return Map.of();
            }
            return json.readValue(raw.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    public long saveMaster(String kind, Long id, Master body) {
        check(MASTER_KINDS.contains(kind), "Unknown master kind");
        Map<String, Object> existing = null;
        if (id != null) {
            existing = lockMaster(id);
            check(kind.equals(existing.get("kind")), "Master kind mismatch");
        }
        if (Set.of("zone", "location").contains(kind)) {
            check(body.parentId() != null, "Parent is required");
            var newParent = lockMaster(body.parentId());
            check((kind.equals("zone") ? "warehouse" : "zone").equals(newParent.get("kind")), "Invalid parent kind");
            if (existing != null) {
                Long oldParentId = existing.get("parent_id") == null ? null : ((Number) existing.get("parent_id")).longValue();
                if (!Objects.equals(oldParentId, body.parentId())) {
                    long oldWarehouse = kind.equals("zone") ? oldParentId : warehouseForLocation(id);
                    long newWarehouse = kind.equals("zone")
                        ? body.parentId()
                        : ((Number) newParent.get("parent_id")).longValue();
                    if (oldWarehouse != newWarehouse) {
                        ensureNotReferencedByStockOrDocs(kind, id);
                    }
                }
            }
        } else if (kind.equals("category") && body.parentId() != null) {
            check("category".equals(lockMaster(body.parentId()).get("kind")), "Invalid category parent");
            // Lock category rows to serialize concurrent hierarchy reparenting.
            db.queryForList("SELECT id FROM master_record WHERE kind='category' ORDER BY id FOR UPDATE");
            Long cursor = body.parentId();
            Set<Long> seen = new HashSet<>();
            while (cursor != null) {
                check(!cursor.equals(id) && seen.add(cursor), "Category tree cycle");
                Object parent = master(cursor).get("parent_id");
                cursor = parent == null ? null : ((Number) parent).longValue();
            }
        } else {
            check(body.parentId() == null, "This master kind has no parent");
        }

        if (kind.equals("product") && body.properties() != null) {
            BigDecimal min = parseDecimalProp(body.properties(), "minStock", BigDecimal.ZERO, true);
            BigDecimal max = parseDecimalProp(body.properties(), "maxStock", BigDecimal.ZERO, true);
            int days = parseIntProp(body.properties(), "expiryWarningDays", 30, true);
            check(
                min.signum() >= 0 && max.signum() >= 0 && (max.signum() == 0 || max.compareTo(min) >= 0) && days >= 0 && days <= 3650,
                "Invalid stock thresholds or warning days"
            );
        }

        String text;
        try {
            text = json.writeValueAsString(body.properties() == null ? Map.of() : body.properties());
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
        if (id == null) {
            return insert(
                "INSERT INTO master_record(kind,code,name,parent_id,properties) VALUES(?,?,?,?,?)",
                kind, body.code(), body.name(), body.parentId(), text
            );
        }
        db.update(
            "UPDATE master_record SET code=?,name=?,parent_id=?,properties=? WHERE id=?",
            body.code(), body.name(), body.parentId(), text, id
        );
        return id;
    }

    private void ensureNotReferencedByStockOrDocs(String kind, long id) {
        if (kind.equals("location")) {
            check(db.queryForObject("SELECT COUNT(*) FROM inventory WHERE location_id=?", Long.class, id) == 0,
                "Cannot move location with inventory to another warehouse");
            check(db.queryForObject("SELECT COUNT(*) FROM document_line WHERE location_id=? OR target_location_id=?", Long.class, id, id) == 0,
                "Cannot move location referenced by documents to another warehouse");
        } else if (kind.equals("zone")) {
            check(db.queryForObject(
                "SELECT COUNT(*) FROM inventory i JOIN master_record l ON l.id=i.location_id WHERE l.parent_id=?",
                Long.class, id
            ) == 0, "Cannot move zone with inventory to another warehouse");
            check(db.queryForObject(
                "SELECT COUNT(*) FROM document_line dl JOIN master_record l ON l.id=dl.location_id OR l.id=dl.target_location_id WHERE l.parent_id=?",
                Long.class, id
            ) == 0, "Cannot move zone referenced by documents to another warehouse");
        }
    }

    @Transactional
    public void deleteMaster(long id) {
        lockMaster(id);
        check(db.queryForObject("SELECT COUNT(*) FROM master_record WHERE parent_id=? AND active=TRUE", Long.class, id) == 0,
            "Master has children");
        check(db.queryForObject("SELECT COUNT(*) FROM inventory WHERE product_id=? OR location_id=?", Long.class, id, id) == 0,
            "Master is referenced by inventory");
        check(db.queryForObject("SELECT COUNT(*) FROM document_line WHERE product_id=? OR location_id=? OR target_location_id=?", Long.class, id, id, id) == 0,
            "Master is referenced by documents");
        check(db.queryForObject("SELECT COUNT(*) FROM warehouse_document WHERE partner_id=? OR warehouse_id=?", Long.class, id, id) == 0,
            "Master is referenced by document headers");
        db.update("UPDATE master_record SET active=FALSE WHERE id=?", id);
    }

    public Map<String, Object> masters(String kind, String q, int page, int size) {
        check(MASTER_KINDS.contains(kind), "Unknown master kind");
        check(page >= 1 && page <= 1_000_000 && size >= 1 && size <= 200, "Invalid page or size");
        long offset = (long) (page - 1) * size;
        String match = likeTerm(q);
        return Map.of(
            "items",
            db.queryForList(
                "SELECT * FROM master_record WHERE kind=? AND active=TRUE AND (name LIKE ? ESCAPE '!' OR code LIKE ? ESCAPE '!') ORDER BY id DESC LIMIT ? OFFSET ?",
                kind, match, match, size, offset
            ),
            "total",
            db.queryForObject(
                "SELECT COUNT(*) FROM master_record WHERE kind=? AND active=TRUE AND (name LIKE ? ESCAPE '!' OR code LIKE ? ESCAPE '!')",
                Long.class, kind, match, match
            )
        );
    }

    public List<Map<String, Object>> exportMasters(String kind) {
        check(MASTER_KINDS.contains(kind), "Unknown master kind");
        return db.queryForList("SELECT * FROM master_record WHERE kind=? AND active=TRUE ORDER BY id", kind);
    }

    private void validateDraft(Draft body) {
        check(DOC_KINDS.contains(body.kind()), "Unknown document kind");
        Set<String> types = body.kind().equals("INBOUND")
            ? Set.of("PURCHASE", "RETURN", "OTHER")
            : body.kind().equals("OUTBOUND")
                ? Set.of("SALE", "TRANSFER", "SCRAP", "OTHER")
                : Set.of("OTHER");
        check(types.contains(body.subtype()), "Invalid business type for document kind");
        String partnerKind = body.subtype().equals("PURCHASE")
            ? "supplier"
            : Set.of("SALE", "RETURN").contains(body.subtype()) ? "customer" : null;
        if (partnerKind != null) {
            check(body.partnerId() != null, "Supplier/customer is required for this business type");
        }
        if (body.partnerId() != null) {
            String actual = master(body.partnerId()).get("kind").toString();
            check(partnerKind == null ? Set.of("supplier", "customer").contains(actual) : partnerKind.equals(actual),
                "Wrong supplier/customer kind");
        }
        long warehouse = sourceWarehouse(body);
        check("warehouse".equals(master(warehouse).get("kind")), "Warehouse required");

        Set<String> countSeen = body.kind().equals("COUNT") ? new HashSet<>() : null;
        for (Line l : body.lines()) {
            check(l.productionDate() == null || l.expiryDate() == null || !l.expiryDate().isBefore(l.productionDate()),
                "Expiry precedes production date");
            check("product".equals(master(l.productId()).get("kind")), "Product required");
            check("location".equals(master(l.locationId()).get("kind")), "Location required");
            check(warehouseForLocation(l.locationId()) == warehouse, "Location does not belong to selected warehouse");
            if (body.kind().equals("COUNT")) {
                check(l.quantity().signum() >= 0, "Count cannot be negative");
                String key = l.productId() + "/" + l.locationId() + "/" + StockLocks.normalizeBatch(l.batch());
                check(countSeen.add(key), "Duplicate product/location/batch lines are not allowed in COUNT documents");
            } else if (body.kind().equals("ADJUST")) {
                check(l.quantity().signum() != 0, "Adjustment cannot be zero");
            } else {
                check(l.quantity().signum() > 0, "Quantity must be positive");
            }
            if (body.kind().equals("MOVE")) {
                check(l.targetLocationId() != null && l.targetLocationId() != l.locationId(), "Different target location required");
                check("location".equals(master(l.targetLocationId()).get("kind")), "Target location required");
            } else {
                check(l.targetLocationId() == null, "Target location is only allowed for MOVE documents");
            }
        }

        // Draft outbound checks include duplicate product/location/batch lines together (case-normalized).
        if (body.kind().equals("OUTBOUND")) {
            Map<String, BigDecimal> totals = new HashMap<>();
            for (Line l : body.lines()) {
                String batch = StockLocks.normalizeBatch(l.batch());
                String key = l.productId() + "/" + l.locationId() + "/" + batch;
                BigDecimal n = totals.merge(key, l.quantity(), BigDecimal::add);
                var rows = db.queryForList(
                    "SELECT quantity - frozen AS available FROM inventory WHERE product_id=? AND location_id=? AND batch=?",
                    l.productId(), l.locationId(), batch
                );
                check(!rows.isEmpty() && ((BigDecimal) rows.getFirst().get("available")).compareTo(n) >= 0,
                    "Insufficient available inventory for outbound draft");
            }
        }
    }

    private long warehouseForLocation(long id) {
        var location = master(id);
        check("location".equals(location.get("kind")), "Location required");
        var zone = master(((Number) location.get("parent_id")).longValue());
        check("zone".equals(zone.get("kind")), "Location parent must be a zone");
        return ((Number) zone.get("parent_id")).longValue();
    }

    private long sourceWarehouse(Draft body) {
        check(body.lines() != null && !body.lines().isEmpty(), "At least one document line required");
        return body.warehouseId() != null ? body.warehouseId() : warehouseForLocation(body.lines().getFirst().locationId());
    }

    @Transactional
    public long create(Draft body, long userId) {
        validateDraft(body);
        String day = utcToday().format(DateTimeFormatter.BASIC_ISO_DATE);
        locks.acquire(List.of("sequence:" + body.kind() + ":" + day));
        var sequences = db.queryForList(
            "SELECT next_value FROM document_sequence WHERE kind=? AND day_key=? FOR UPDATE",
            body.kind(), day
        );
        long sequence = sequences.isEmpty() ? 1 : ((Number) sequences.getFirst().get("next_value")).longValue();
        if (sequences.isEmpty()) {
            db.update("INSERT INTO document_sequence(kind,day_key,next_value) VALUES(?,?,?)", body.kind(), day, 2);
        } else {
            db.update("UPDATE document_sequence SET next_value=? WHERE kind=? AND day_key=?", sequence + 1, body.kind(), day);
        }
        String prefix = Map.of(
            "INBOUND", "RK", "OUTBOUND", "CK", "MOVE", "YK",
            "ADJUST", "TZ", "COUNT", "PD", "FREEZE", "DJ", "UNFREEZE", "JD"
        ).get(body.kind());
        String number = prefix + day + String.format("%04d", sequence);
        long id = insert(
            "INSERT INTO warehouse_document(number,kind,status,note,created_by,partner_id,warehouse_id,business_type) VALUES(?,?,?,?,?,?,?,?)",
            number, body.kind(), "DRAFT", body.note() == null ? "" : body.note(), userId,
            body.partnerId(), sourceWarehouse(body), body.subtype()
        );
        persistLines(id, body.lines());
        return id;
    }

    private void persistLines(long id, List<Line> lines) {
        for (Line l : lines) {
            db.update(
                "INSERT INTO document_line(document_id,product_id,location_id,target_location_id,batch,quantity,unit_price,production_date,expiry_date) VALUES(?,?,?,?,?,?,?,?,?)",
                id, l.productId(), l.locationId(), l.targetLocationId(),
                StockLocks.normalizeBatch(l.batch()), l.quantity(),
                l.unitPrice() == null ? BigDecimal.ZERO : l.unitPrice(),
                l.productionDate(), l.expiryDate()
            );
        }
    }

    @Transactional
    public void updateDraft(long id, Draft body) {
        var d = one("SELECT * FROM warehouse_document WHERE id=? FOR UPDATE", id);
        check("DRAFT".equals(d.get("status")), "Only draft documents can be edited");
        check(body.kind().equals(d.get("kind")), "Cannot change document kind");
        validateDraft(body);
        db.update("DELETE FROM document_line WHERE document_id=?", id);
        persistLines(id, body.lines());
        db.update(
            "UPDATE warehouse_document SET note=?,partner_id=?,warehouse_id=?,business_type=? WHERE id=?",
            body.note() == null ? "" : body.note(), body.partnerId(), sourceWarehouse(body), body.subtype(), id
        );
    }

    @Transactional
    public void deleteDraft(long id) {
        var d = one("SELECT * FROM warehouse_document WHERE id=? FOR UPDATE", id);
        check("DRAFT".equals(d.get("status")), "Only draft documents can be deleted");
        db.update("DELETE FROM document_request WHERE document_id=?", id);
        db.update("DELETE FROM document_line WHERE document_id=?", id);
        db.update("DELETE FROM warehouse_document WHERE id=?", id);
    }

    @Transactional
    public void cancel(long id) {
        check(
            db.update("UPDATE warehouse_document SET status='CANCELLED' WHERE id=? AND status IN ('DRAFT','SUBMITTED')", id) == 1,
            "Only draft or submitted documents can be cancelled"
        );
    }

    public Map<String, Object> document(long id) {
        var d = one(
            "SELECT d.*,p.name AS partner_name,w.name AS warehouse_name FROM warehouse_document d " +
            "LEFT JOIN master_record p ON p.id=d.partner_id " +
            "LEFT JOIN master_record w ON w.id=d.warehouse_id WHERE d.id=?",
            id
        );
        d.put("lines", db.queryForList("SELECT * FROM document_line WHERE document_id=? ORDER BY id", id));
        return d;
    }

    public List<Map<String, Object>> documents(String kind, String status) {
        return filteredDocuments(kind, status, "", null, null, "", null, null, 0, 200);
    }

    private List<Object> documentArgs(
        String kind, String status, String number, Long warehouse, Long partner, String type, LocalDate from, LocalDate to
    ) {
        check(from == null || to == null || !from.isAfter(to), "Start date is after end date");
        var args = new ArrayList<Object>();
        Collections.addAll(
            args,
            kind, kind,
            status, status,
            likeTerm(number),
            warehouse, warehouse,
            partner, partner,
            type, type,
            from, from == null ? null : from.atStartOfDay(),
            to, to == null ? null : to.plusDays(1).atStartOfDay()
        );
        return args;
    }

    private static final String DOCUMENT_WHERE =
        " WHERE (?='' OR d.kind=?) AND (?='' OR d.status=?) AND d.number LIKE ? ESCAPE '!' " +
        "AND (? IS NULL OR d.warehouse_id=?) AND (? IS NULL OR d.partner_id=?) " +
        "AND (?='' OR d.business_type=?) AND (? IS NULL OR d.created_at>=?) AND (? IS NULL OR d.created_at<?) ";

    private List<Map<String, Object>> filteredDocuments(
        String kind, String status, String number, Long warehouse, Long partner, String type,
        LocalDate from, LocalDate to, long offset, int size
    ) {
        var args = documentArgs(kind, status, number, warehouse, partner, type, from, to);
        Collections.addAll(args, size, offset);
        return db.queryForList(
            "SELECT d.*,p.name AS partner_name,w.name AS warehouse_name FROM warehouse_document d " +
            "LEFT JOIN master_record p ON p.id=d.partner_id " +
            "LEFT JOIN master_record w ON w.id=d.warehouse_id" +
            DOCUMENT_WHERE + " ORDER BY d.id DESC LIMIT ? OFFSET ?",
            args.toArray()
        );
    }

    public Map<String, Object> documentPage(
        String kind, String status, String number, Long warehouse, Long partner, String type,
        LocalDate from, LocalDate to, int page, int size
    ) {
        check(page >= 1 && size >= 1 && size <= 200 && page <= 1_000_000, "Invalid page or size");
        long offset = (long) (page - 1) * size;
        var args = documentArgs(kind, status, number, warehouse, partner, type, from, to);
        return Map.of(
            "items", filteredDocuments(kind, status, number, warehouse, partner, type, from, to, offset, size),
            "total", db.queryForObject("SELECT COUNT(*) FROM warehouse_document d" + DOCUMENT_WHERE, Long.class, args.toArray()),
            "page", page,
            "size", size
        );
    }

    @Transactional
    public void submit(long id) {
        check(
            db.update("UPDATE warehouse_document SET status='SUBMITTED' WHERE id=? AND status='DRAFT'", id) == 1,
            "Only a draft can be submitted"
        );
    }

    @Transactional
    public void reject(long id) {
        check(
            db.update("UPDATE warehouse_document SET status='REJECTED' WHERE id=? AND status='SUBMITTED'", id) == 1,
            "Only submitted documents can be rejected"
        );
    }

    @Transactional
    public void approve(long id, long userId) {
        var d = one("SELECT * FROM warehouse_document WHERE id=? FOR UPDATE", id);
        if ("APPROVED".equals(d.get("status"))) {
            return; // Retrying approval cannot apply stock twice.
        }
        check("SUBMITTED".equals(d.get("status")), "Only submitted documents can be approved");
        String kind = d.get("kind").toString();
        var lines = db.queryForList("SELECT * FROM document_line WHERE document_id=? ORDER BY id", id);
        List<String> keys = new ArrayList<>();
        for (var row : lines) {
            long product = ((Number) row.get("product_id")).longValue();
            String batch = StockLocks.normalizeBatch(Objects.toString(row.get("batch"), ""));
            keys.add(StockLocks.stock(product, ((Number) row.get("location_id")).longValue(), batch));
            if (row.get("target_location_id") != null) {
                keys.add(StockLocks.stock(product, ((Number) row.get("target_location_id")).longValue(), batch));
            }
        }
        locks.acquire(keys);
        for (var row : lines) {
            long product = ((Number) row.get("product_id")).longValue();
            long loc = ((Number) row.get("location_id")).longValue();
            String batch = StockLocks.normalizeBatch(Objects.toString(row.get("batch"), ""));
            BigDecimal n = (BigDecimal) row.get("quantity");
            Date production = (Date) row.get("production_date");
            Date expiry = (Date) row.get("expiry_date");
            switch (kind) {
                case "INBOUND", "ADJUST" -> change(id, product, loc, batch, n, BigDecimal.ZERO, false, production, expiry);
                case "OUTBOUND" -> change(id, product, loc, batch, n.negate(), BigDecimal.ZERO, false, null, null);
                case "COUNT" -> change(id, product, loc, batch, n, BigDecimal.ZERO, true, production, expiry);
                case "FREEZE" -> change(id, product, loc, batch, BigDecimal.ZERO, n, false, null, null);
                case "UNFREEZE" -> change(id, product, loc, batch, BigDecimal.ZERO, n.negate(), false, null, null);
                case "MOVE" -> {
                    var sourceRows = db.queryForList(
                        "SELECT * FROM inventory WHERE product_id=? AND location_id=? AND batch=? FOR UPDATE",
                        product, loc, batch
                    );
                    check(!sourceRows.isEmpty(), "Insufficient source inventory for move");
                    var source = sourceRows.getFirst();
                    change(id, product, loc, batch, n.negate(), BigDecimal.ZERO, false, null, null);
                    change(
                        id, product, ((Number) row.get("target_location_id")).longValue(), batch,
                        n, BigDecimal.ZERO, false, (Date) source.get("production_date"), (Date) source.get("expiry_date")
                    );
                }
                default -> throw new IllegalStateException("Unknown document kind");
            }
        }
        db.update(
            "UPDATE warehouse_document SET status='APPROVED',approved_by=?,approved_at=CURRENT_TIMESTAMP WHERE id=?",
            userId, id
        );
    }

    private void change(
        long doc, long product, long loc, String rawBatch, BigDecimal delta, BigDecimal freeze,
        boolean count, Date production, Date expiry
    ) {
        String batch = StockLocks.normalizeBatch(rawBatch);
        var rows = db.queryForList(
            "SELECT * FROM inventory WHERE product_id=? AND location_id=? AND batch=? FOR UPDATE",
            product, loc, batch
        );
        if (rows.isEmpty()) {
            db.update(
                "INSERT INTO inventory(product_id,location_id,batch,production_date,expiry_date) VALUES(?,?,?,?,?)",
                product, loc, batch, production, expiry
            );
        }
        var row = one(
            "SELECT * FROM inventory WHERE product_id=? AND location_id=? AND batch=? FOR UPDATE",
            product, loc, batch
        );
        BigDecimal old = (BigDecimal) row.get("quantity");
        Date currentProd = (Date) row.get("production_date");
        Date currentExp = (Date) row.get("expiry_date");
        if (production != null) {
            if (old.signum() > 0 && currentProd != null) {
                check(Objects.equals(production, currentProd), "Production date differs for the same stock batch");
            }
            currentProd = production;
        }
        if (expiry != null) {
            if (old.signum() > 0 && currentExp != null) {
                check(Objects.equals(expiry, currentExp), "Expiry date differs for the same stock batch");
            }
            currentExp = expiry;
        }
        BigDecimal frozen = ((BigDecimal) row.get("frozen")).add(freeze);
        BigDecimal next = count ? delta : old.add(delta);
        check(next.signum() >= 0 && frozen.signum() >= 0 && next.compareTo(frozen) >= 0,
            "Insufficient available stock or invalid frozen quantity");
        db.update(
            "UPDATE inventory SET quantity=?,frozen=?,production_date=?,expiry_date=? WHERE id=?",
            next, frozen, currentProd, currentExp, row.get("id")
        );
        db.update(
            "INSERT INTO stock_event(document_id,product_id,location_id,batch,quantity_delta,frozen_delta,balance) VALUES(?,?,?,?,?,?,?)",
            doc, product, loc, batch, next.subtract(old), freeze, next
        );
    }

    public List<Map<String, Object>> inventory(String q) {
        String term = likeTerm(q);
        return db.queryForList(
            "SELECT i.*,i.quantity-i.frozen AS available,p.name AS product_name,l.name AS location_name,z.name AS zone_name,w.name AS warehouse_name,p.properties " +
            "FROM inventory i " +
            "JOIN master_record p ON p.id=i.product_id " +
            "JOIN master_record l ON l.id=i.location_id " +
            "JOIN master_record z ON z.id=l.parent_id " +
            "JOIN master_record w ON w.id=z.parent_id " +
            "WHERE p.name LIKE ? ESCAPE '!' OR p.code LIKE ? ESCAPE '!' OR w.name LIKE ? ESCAPE '!' OR l.name LIKE ? ESCAPE '!' " +
            "ORDER BY i.id LIMIT 500",
            term, term, term, term
        );
    }

    public List<Map<String, Object>> events() {
        return db.queryForList("SELECT * FROM stock_event ORDER BY id DESC LIMIT 500");
    }

    public List<Map<String, Object>> alerts() {
        List<Map<String, Object>> products = db.queryForList(
            "SELECT id, name, properties FROM master_record WHERE kind='product' AND active=TRUE ORDER BY id"
        );
        if (products.isEmpty()) {
            return List.of();
        }
        Map<Long, BigDecimal> availableByProduct = new HashMap<>();
        for (var row : db.queryForList(
            "SELECT product_id, COALESCE(SUM(quantity - frozen), 0) AS available FROM inventory GROUP BY product_id"
        )) {
            availableByProduct.put(((Number) row.get("product_id")).longValue(), (BigDecimal) row.get("available"));
        }
        Map<Long, List<Map<String, Object>>> batchesByProduct = new HashMap<>();
        for (var batch : db.queryForList(
            "SELECT product_id, location_id, batch, quantity, frozen, expiry_date FROM inventory WHERE quantity > 0 AND expiry_date IS NOT NULL ORDER BY id"
        )) {
            long pid = ((Number) batch.get("product_id")).longValue();
            batchesByProduct.computeIfAbsent(pid, k -> new ArrayList<>()).add(batch);
        }

        LocalDate today = utcToday();
        List<Map<String, Object>> result = new ArrayList<>();
        for (var product : products) {
            long pid = ((Number) product.get("id")).longValue();
            var p = props(product);
            BigDecimal min = parseDecimalProp(p, "minStock", BigDecimal.ZERO, false);
            BigDecimal max = parseDecimalProp(p, "maxStock", BigDecimal.ZERO, false);
            BigDecimal available = availableByProduct.getOrDefault(pid, BigDecimal.ZERO);
            if (available.compareTo(min) < 0) {
                result.add(Map.of(
                    "type", "LOW_STOCK",
                    "product", product.get("name"),
                    "productId", pid,
                    "available", available,
                    "gap", min.subtract(available)
                ));
            }
            if (max.signum() > 0 && available.compareTo(max) > 0) {
                result.add(Map.of(
                    "type", "OVER_STOCK",
                    "product", product.get("name"),
                    "productId", pid,
                    "available", available,
                    "gap", available.subtract(max)
                ));
            }
            int warningDays = parseIntProp(p, "expiryWarningDays", 30, false);
            LocalDate cutoff = today.plusDays(Math.max(0, warningDays));
            for (var batch : batchesByProduct.getOrDefault(pid, List.of())) {
                LocalDate expiry = ((Date) batch.get("expiry_date")).toLocalDate();
                if (!expiry.isAfter(cutoff)) {
                    result.add(Map.of(
                        "type", expiry.isBefore(today) ? "EXPIRED" : "EXPIRING",
                        "product", product.get("name"),
                        "productId", pid,
                        "locationId", batch.get("location_id"),
                        "batch", batch.get("batch"),
                        "available", ((BigDecimal) batch.get("quantity")).subtract((BigDecimal) batch.get("frozen")),
                        "expiryDate", batch.get("expiry_date").toString()
                    ));
                }
            }
        }
        return result;
    }

    public Map<String, Object> dashboard(int days) {
        return dashboard(days, true, true);
    }

    public Map<String, Object> dashboard(int days, boolean includeAlerts, boolean includeInventory) {
        check(days == 7 || days == 30, "Days must be 7 or 30");
        List<Map<String, Object>> trend = List.of();
        long inventoryRows = 0L;
        if (includeInventory) {
            trend = db.queryForList(
                "SELECT CAST(created_at AS DATE) AS stock_day," +
                "SUM(CASE WHEN quantity_delta>0 THEN quantity_delta ELSE 0 END) AS inbound," +
                "SUM(CASE WHEN quantity_delta<0 THEN -quantity_delta ELSE 0 END) AS outbound " +
                "FROM stock_event WHERE created_at>=? GROUP BY CAST(created_at AS DATE) ORDER BY stock_day",
                Date.valueOf(utcToday().minusDays(days - 1))
            );
            for (var row : trend) {
                row.put("day", row.remove("stock_day"));
            }
            inventoryRows = db.queryForObject("SELECT COUNT(*) FROM inventory", Long.class);
        }
        long pending = db.queryForObject("SELECT COUNT(*) FROM warehouse_document WHERE status='SUBMITTED'", Long.class);
        return Map.of(
            "inventoryRows", inventoryRows,
            "pending", pending,
            "alerts", includeAlerts ? alerts() : List.of(),
            "trend", trend
        );
    }
}
