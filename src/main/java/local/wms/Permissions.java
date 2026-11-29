package local.wms;

import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@DependsOn("schemaUpgrade")
public class Permissions {
    public static final String ROLE_CODE_REGEX = "[A-Z][A-Z0-9_]{1,19}";
    public static final Set<String> BUILTIN_ROLES = Set.of("ADMIN", "OPERATOR", "VIEWER", "AUDITOR");
    public static final List<String> CATALOG = List.of(
        "dashboard.read", "masters.read", "masters.write", "inventory.read",
        "documents.read", "documents.write", "documents.approve", "alerts.read",
        "agent.use", "users.manage", "roles.manage", "menus.manage"
    );
    public static final List<String> MENU_IDS = List.of(
        "dashboard", "masters", "inventory", "documents", "alerts", "agent", "users", "roles", "menus"
    );

    private final JdbcTemplate db;
    private final StockLocks locks;

    public Permissions(JdbcTemplate db, StockLocks locks) {
        this.db = db;
        this.locks = locks;
    }

    public record Role(
        @Pattern(regexp = ROLE_CODE_REGEX) @NotNull String code,
        @NotBlank @Size(max = 100) String name,
        boolean active,
        @NotNull Set<String> permissions
    ) {}

    public record Menu(
        @NotBlank @Size(max = 100) String label,
        @NotBlank String permissionKey,
        int sortOrder,
        boolean active
    ) {}

    public static String requireValidRoleCode(String code) {
        if (code == null || !code.matches(ROLE_CODE_REGEX)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Role code must match [A-Z][A-Z0-9_]{1,19}");
        }
        return code;
    }

    @PostConstruct
    void seed() {
        locks.withAdvisoryLock("wms-business-seed", () -> {
            seedRole("ADMIN", "系统管理员", new HashSet<>(CATALOG));
            seedRole("OPERATOR", "仓管员", Set.of("dashboard.read", "masters.read", "masters.write", "inventory.read", "documents.read", "documents.write", "alerts.read", "agent.use"));
            seedRole("VIEWER", "只读用户", Set.of("dashboard.read", "masters.read", "inventory.read", "documents.read", "alerts.read", "agent.use"));
            seedRole("AUDITOR", "审核员", Set.of("dashboard.read", "masters.read", "inventory.read", "documents.read", "documents.approve", "alerts.read"));
            String[] labels = {"总览", "基础资料", "库存与流水", "业务单据", "库存预警", "仓储 Agent", "用户权限", "角色权限", "菜单配置"};
            String[] keys = {"dashboard.read", "masters.read", "inventory.read", "documents.read", "alerts.read", "agent.use", "users.manage", "roles.manage", "menus.manage"};
            for (int i = 0; i < MENU_IDS.size(); i++) {
                if (locks.isMysql()) {
                    db.update(
                        "INSERT IGNORE INTO app_menu(id,label,permission_key,sort_order) VALUES(?,?,?,?)",
                        MENU_IDS.get(i), labels[i], keys[i], i * 10
                    );
                } else {
                    db.update(
                        "INSERT INTO app_menu(id,label,permission_key,sort_order) SELECT ?,?,?,? WHERE NOT EXISTS (SELECT 1 FROM app_menu WHERE id=?)",
                        MENU_IDS.get(i), labels[i], keys[i], i * 10, MENU_IDS.get(i)
                    );
                }
            }
            return null;
        });
    }

    private void seedRole(String code, String name, Set<String> permissions) {
        boolean inserted;
        if (locks.isMysql()) {
            inserted = db.update("INSERT IGNORE INTO app_role(code,name) VALUES(?,?)", code, name) > 0;
        } else {
            inserted = db.update(
                "INSERT INTO app_role(code,name) SELECT ?,? WHERE NOT EXISTS (SELECT 1 FROM app_role WHERE code=?)",
                code, name, code
            ) > 0;
        }
        if (!inserted) {
            return;
        }
        for (String p : permissions) {
            if (locks.isMysql()) {
                db.update("INSERT IGNORE INTO role_permission(role_code,permission_key) VALUES(?,?)", code, p);
            } else {
                db.update(
                    "INSERT INTO role_permission(role_code,permission_key) SELECT ?,? WHERE NOT EXISTS (SELECT 1 FROM role_permission WHERE role_code=? AND permission_key=?)",
                    code, p, code, p
                );
            }
        }
    }

    public boolean active(String role) {
        if (role == null || !role.matches(ROLE_CODE_REGEX)) {
            return false;
        }
        return db.queryForObject("SELECT COUNT(*) FROM app_role WHERE code=? AND active=TRUE", Long.class, role) > 0;
    }

    public List<String> forRole(String role) {
        if ("ADMIN".equalsIgnoreCase(role)) {
            return CATALOG;
        }
        return db.queryForList(
            "SELECT permission_key FROM role_permission WHERE role_code=? ORDER BY permission_key",
            String.class, role
        );
    }

    public List<Map<String, Object>> menus(String role) {
        Set<String> allowed = new HashSet<>(forRole(role));
        return db.queryForList("SELECT id,label,permission_key,sort_order,active FROM app_menu WHERE active=TRUE ORDER BY sort_order,id")
            .stream()
            .filter(m -> allowed.contains(m.get("permission_key").toString()))
            .toList();
    }

    public List<Map<String, Object>> allMenus() {
        return db.queryForList("SELECT * FROM app_menu ORDER BY sort_order,id");
    }

    public List<Map<String, Object>> roles() {
        var rows = db.queryForList("SELECT * FROM app_role ORDER BY code");
        for (var row : rows) {
            row.put("permissions", forRole(row.get("code").toString()));
        }
        return rows;
    }

    @Transactional
    public void saveRole(Role role, boolean create) {
        saveRole(null, role, create);
    }

    @Transactional
    public void saveRole(Auth.User actor, Role role, boolean create) {
        String code = requireValidRoleCode(role.code());
        if (!CATALOG.containsAll(role.permissions())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown permission");
        }
        if ("ADMIN".equalsIgnoreCase(code)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Built-in ADMIN role is protected");
        }
        if (actor != null && !"ADMIN".equalsIgnoreCase(actor.role())) {
            if (code.equalsIgnoreCase(actor.role())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot modify your own role");
            }
            Set<String> actorPerms = new HashSet<>(actor.permissions());
            if (!actorPerms.containsAll(role.permissions())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot grant permissions you do not hold");
            }
            if (!create) {
                var existing = db.queryForList("SELECT code FROM app_role WHERE code=? FOR UPDATE", code);
                if (existing.isEmpty()) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Role not found");
                }
                if (!actorPerms.containsAll(forRole(code))) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot modify a role with permissions outside your own");
                }
            }
        }
        if (create) {
            db.update("INSERT INTO app_role(code,name,active) VALUES(?,?,?)", code, role.name(), role.active());
        } else if (db.update("UPDATE app_role SET name=?,active=? WHERE code=?", role.name(), role.active(), code) != 1) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Role not found");
        }
        db.update("DELETE FROM role_permission WHERE role_code=?", code);
        for (String p : role.permissions()) {
            db.update("INSERT INTO role_permission(role_code,permission_key) VALUES(?,?)", code, p);
        }
    }

    @Transactional
    public void deleteRole(String code) {
        deleteRole(null, code);
    }

    @Transactional
    public void deleteRole(Auth.User actor, String rawCode) {
        String code = requireValidRoleCode(rawCode);
        if (BUILTIN_ROLES.contains(code.toUpperCase(Locale.ROOT))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Built-in role cannot be deleted; edit permissions or disable it");
        }
        if (actor != null && !"ADMIN".equalsIgnoreCase(actor.role())) {
            if (code.equalsIgnoreCase(actor.role())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot delete your own role");
            }
            var existing = db.queryForList("SELECT code FROM app_role WHERE code=? FOR UPDATE", code);
            if (existing.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Role not found");
            }
            if (!new HashSet<>(actor.permissions()).containsAll(forRole(code))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot delete a role with permissions outside your own");
            }
        }
        if (db.queryForObject("SELECT COUNT(*) FROM app_user WHERE role=?", Long.class, code) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Role is assigned to users");
        }
        if (db.update("DELETE FROM app_role WHERE code=?", code) != 1) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Role not found");
        }
        db.update("DELETE FROM role_permission WHERE role_code=?", code);
    }

    public void saveMenu(String id, Menu m) {
        if (!CATALOG.contains(m.permissionKey()) || !MENU_IDS.contains(id)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown menu or permission");
        }
        if (Set.of("users", "roles", "menus").contains(id) && !m.permissionKey().equals(id + ".manage")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Administration menu permission is fixed");
        }
        if (!m.active() && id.equals("menus")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Keep the menu administration entry available");
        }
        db.update(
            "UPDATE app_menu SET label=?,permission_key=?,sort_order=?,active=? WHERE id=?",
            m.label(), m.permissionKey(), m.sortOrder(), m.active(), id
        );
    }
}
