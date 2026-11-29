package local.wms;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Auth {
    private static final int MAX_PASSWORD_BYTES = 72;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String secret;
    private final String adminPassword;
    private final Permissions permissions;
    private final StockLocks locks;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final String dummyHash;

    public Auth(
        JdbcTemplate db,
        ObjectMapper json,
        @Value("${wms.jwt-secret}") String secret,
        @Value("${wms.admin-password}") String adminPassword,
        Permissions permissions,
        StockLocks locks
    ) {
        this.db = db;
        this.json = json;
        this.secret = secret;
        this.adminPassword = adminPassword;
        this.permissions = permissions;
        this.locks = locks;
        this.dummyHash = passwords.encode("dummy-timing-equalizer-password");
    }

    @PostConstruct
    void initialize() {
        if (secret.length() < 32) {
            throw new IllegalStateException("JWT_SECRET must have at least 32 characters");
        }
        locks.withAdvisoryLock("wms-business-auth-init", () -> {
            if (db.queryForObject("SELECT COUNT(*) FROM app_user", Long.class) == 0) {
                validatePasswordStrength(adminPassword, true);
                if (locks.isMysql()) {
                    db.update(
                        "INSERT IGNORE INTO app_user(username,password_hash,role) VALUES(?,?,?)",
                        "admin", passwords.encode(adminPassword), "ADMIN"
                    );
                } else {
                    db.update(
                        "INSERT INTO app_user(username,password_hash,role) SELECT ?,?,? WHERE NOT EXISTS (SELECT 1 FROM app_user WHERE username=?)",
                        "admin", passwords.encode(adminPassword), "ADMIN", "admin"
                    );
                }
            }
            return null;
        });
    }

    public record User(long id, String username, String role, String jti, long exp, List<String> permissions) {}

    private void validatePasswordStrength(String password, boolean startup) {
        if (password == null || password.length() < 12) {
            if (startup) {
                throw new IllegalStateException("ADMIN_PASSWORD must have at least 12 characters");
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must be at least 12 characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            if (startup) {
                throw new IllegalStateException("ADMIN_PASSWORD must not exceed 72 UTF-8 bytes");
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must not exceed 72 UTF-8 bytes");
        }
    }

    private String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private byte[] sign(String value) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }

    public Map<String, Object> login(String username, String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            passwords.matches("oversized", dummyHash);
            throw denied();
        }
        var rows = db.queryForList("SELECT * FROM app_user WHERE username=?", username);
        if (rows.isEmpty()) {
            // Equalize BCrypt work when username does not exist.
            passwords.matches(password, dummyHash);
            throw denied();
        }
        var row = rows.getFirst();
        if (!passwords.matches(password, row.get("password_hash").toString())) {
            throw denied();
        }
        if (!permissions.active(row.get("role").toString())) {
            throw denied();
        }
        try {
            var payload = Map.of(
                "sub", row.get("id").toString(),
                "username", username,
                "role", row.get("role"),
                "jti", UUID.randomUUID().toString(),
                "exp", Instant.now().getEpochSecond() + 7200,
                "iss", "wms-business"
            );
            String body = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "." + b64(json.writeValueAsBytes(payload));
            return Map.of("token", body + "." + b64(sign(body)), "username", username, "role", row.get("role"));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot sign token", e);
        }
    }

    public User require(HttpServletRequest request, String... roles) {
        User user = verify(request.getHeader("Authorization"));
        if (roles.length > 0 && !Arrays.asList(roles).contains(user.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Role cannot perform this action");
        }
        return user;
    }

    public User permission(HttpServletRequest request, String permission) {
        User user = require(request);
        if (!user.permissions().contains(permission)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing permission: " + permission);
        }
        return user;
    }

    private ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials or expired token");
    }

    private User verify(String header) {
        try {
            if (header == null || !header.startsWith("Bearer ")) {
                throw denied();
            }
            String[] parts = header.substring(7).split("\\.");
            if (parts.length != 3 || !MessageDigest.isEqual(sign(parts[0] + "." + parts[1]), Base64.getUrlDecoder().decode(parts[2]))) {
                throw denied();
            }
            Map<String, Object> h = json.readValue(Base64.getUrlDecoder().decode(parts[0]), new TypeReference<>() {});
            Map<String, Object> p = json.readValue(Base64.getUrlDecoder().decode(parts[1]), new TypeReference<>() {});
            if (!"HS256".equals(h.get("alg")) || !"wms-business".equals(p.get("iss"))) {
                throw denied();
            }
            long exp = ((Number) p.get("exp")).longValue();
            String jti = p.get("jti").toString();
            if (exp <= Instant.now().getEpochSecond()
                || db.queryForObject("SELECT COUNT(*) FROM revoked_token WHERE jti=?", Long.class, jti) > 0) {
                throw denied();
            }
            var row = db.queryForMap("SELECT id,username,role FROM app_user WHERE id=?", Long.parseLong(p.get("sub").toString()));
            String role = row.get("role").toString();
            if (!permissions.active(role)) {
                throw denied();
            }
            return new User(
                ((Number) row.get("id")).longValue(),
                row.get("username").toString(),
                role,
                jti,
                exp,
                permissions.forRole(role)
            );
        } catch (Exception e) {
            throw denied();
        }
    }

    public void logout(User user) {
        db.update("DELETE FROM revoked_token WHERE expires_at<?", Instant.now().getEpochSecond());
        if (locks.isMysql()) {
            db.update("INSERT IGNORE INTO revoked_token(jti,expires_at) VALUES(?,?)", user.jti(), user.exp());
        } else {
            db.update("MERGE INTO revoked_token(jti,expires_at) KEY(jti) VALUES(?,?)", user.jti(), user.exp());
        }
    }

    public void addUser(String name, String password, String role) {
        addUser(null, name, password, role);
    }

    @Transactional
    public void addUser(User actor, String name, String password, String rawRole) {
        String role = Permissions.requireValidRoleCode(rawRole);
        if (name == null || name.isBlank() || name.length() > 80) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid username");
        }
        validatePasswordStrength(password, false);
        if (!permissions.active(role)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown or disabled role");
        }
        if (actor != null && !"ADMIN".equalsIgnoreCase(actor.role())) {
            if ("ADMIN".equalsIgnoreCase(role)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ADMIN assignment is protected");
            }
            Set<String> actorPerms = new HashSet<>(actor.permissions());
            if (!actorPerms.containsAll(permissions.forRole(role))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot assign a role with permissions you do not hold");
            }
        }
        db.update("INSERT INTO app_user(username,password_hash,role) VALUES(?,?,?)", name.trim(), passwords.encode(password), role);
    }

    @Transactional
    public void assignRole(long id, String role) {
        assignRole(null, id, role);
    }

    @Transactional
    public void assignRole(User actor, long id, String rawRole) {
        String role = Permissions.requireValidRoleCode(rawRole);
        if (!permissions.active(role)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown or disabled role");
        }
        // Serialize role assignment so concurrent requests cannot race on ADMIN or privilege checks.
        var users = db.queryForList("SELECT id,role FROM app_user ORDER BY id FOR UPDATE");
        var target = users.stream()
            .filter(x -> ((Number) x.get("id")).longValue() == id)
            .findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
        String currentRole = target.get("role").toString();

        if (actor != null && !"ADMIN".equalsIgnoreCase(actor.role())) {
            if (id == actor.id()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot change your own role");
            }
            if ("ADMIN".equalsIgnoreCase(role) || "ADMIN".equalsIgnoreCase(currentRole)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ADMIN assignment is protected");
            }
            Set<String> actorPerms = new HashSet<>(actor.permissions());
            if (!actorPerms.containsAll(permissions.forRole(role)) || !actorPerms.containsAll(permissions.forRole(currentRole))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot assign or modify users with permissions outside your own");
            }
        }

        if ("ADMIN".equalsIgnoreCase(currentRole)
            && !"ADMIN".equalsIgnoreCase(role)
            && users.stream().filter(x -> "ADMIN".equalsIgnoreCase(x.get("role").toString())).count() == 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot remove the last administrator");
        }
        db.update("UPDATE app_user SET role=? WHERE id=?", role, id);
    }
}
