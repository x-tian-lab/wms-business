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
import org.springframework.web.server.ResponseStatusException;

@Service
public class Auth {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String secret;
    private final String adminPassword;
    private final Permissions permissions;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    public Auth(JdbcTemplate db, ObjectMapper json, @Value("${wms.jwt-secret}") String secret,
                @Value("${wms.admin-password}") String adminPassword,Permissions permissions) {
        this.db=db; this.json=json; this.secret=secret; this.adminPassword=adminPassword;this.permissions=permissions;
    }
    @PostConstruct void initialize() {
        if (secret.length()<32) throw new IllegalStateException("JWT_SECRET must have at least 32 characters");
        if (db.queryForObject("SELECT COUNT(*) FROM app_user",Long.class)==0) {
            if(adminPassword.length()<12) throw new IllegalStateException("ADMIN_PASSWORD must have at least 12 characters");
            db.update("INSERT INTO app_user(username,password_hash,role) VALUES(?,?,?)","admin",passwords.encode(adminPassword),"ADMIN");
        }
    }
    public record User(long id,String username,String role,String jti,long exp,List<String> permissions) {}
    private String b64(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
    private byte[] sign(String value) throws Exception {
        Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }
    public Map<String,Object> login(String username,String password) {
        var rows=db.queryForList("SELECT * FROM app_user WHERE username=?",username);
        if(rows.isEmpty() || !passwords.matches(password,rows.getFirst().get("password_hash").toString())) throw denied();
        var row=rows.getFirst();
        if(!permissions.active(row.get("role").toString()))throw denied();
        try {
            var payload=Map.of("sub",row.get("id").toString(),"username",username,"role",row.get("role"),
                "jti",UUID.randomUUID().toString(),"exp",Instant.now().getEpochSecond()+7200,"iss","wms-business");
            String body=b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))+"."+b64(json.writeValueAsBytes(payload));
            return Map.of("token",body+"."+b64(sign(body)),"username",username,"role",row.get("role"));
        } catch(Exception e) { throw new IllegalStateException("Cannot sign token",e); }
    }
    public User require(HttpServletRequest request,String... roles) {
        User user=verify(request.getHeader("Authorization"));
        if(roles.length>0 && !Arrays.asList(roles).contains(user.role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Role cannot perform this action");
        return user;
    }
    public User permission(HttpServletRequest request,String permission) {
        User user=require(request);
        if(!user.permissions().contains(permission))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Missing permission: "+permission);
        return user;
    }
    private ResponseStatusException denied() { return new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid credentials or expired token"); }
    private User verify(String header) {
        try {
            if(header==null || !header.startsWith("Bearer ")) throw denied();
            String[] parts=header.substring(7).split("\\.");
            if(parts.length!=3 || !MessageDigest.isEqual(sign(parts[0]+"."+parts[1]),Base64.getUrlDecoder().decode(parts[2]))) throw denied();
            Map<String,Object> h=json.readValue(Base64.getUrlDecoder().decode(parts[0]),new TypeReference<>(){});
            Map<String,Object> p=json.readValue(Base64.getUrlDecoder().decode(parts[1]),new TypeReference<>(){});
            if(!"HS256".equals(h.get("alg")) || !"wms-business".equals(p.get("iss"))) throw denied();
            long exp=((Number)p.get("exp")).longValue();String jti=p.get("jti").toString();
            if(exp<=Instant.now().getEpochSecond() || db.queryForObject("SELECT COUNT(*) FROM revoked_token WHERE jti=?",Long.class,jti)>0) throw denied();
            var row=db.queryForMap("SELECT id,username,role FROM app_user WHERE id=?",Long.parseLong(p.get("sub").toString()));
            String role=row.get("role").toString();if(!permissions.active(role))throw denied();
            return new User(((Number)row.get("id")).longValue(),row.get("username").toString(),role,jti,exp,permissions.forRole(role));
        } catch(Exception e) { throw denied(); }
    }
    public void logout(User user) {
        db.update("DELETE FROM revoked_token WHERE expires_at<?",Instant.now().getEpochSecond());
        db.update("INSERT INTO revoked_token(jti,expires_at) VALUES(?,?)",user.jti(),user.exp());
    }
    public void addUser(String name,String password,String role) {
        if(name.isBlank() || name.length()>80 || password.length()<12 || !permissions.active(role))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid user or password (<12 characters)");
        db.update("INSERT INTO app_user(username,password_hash,role) VALUES(?,?,?)",name,passwords.encode(password),role);
    }
    @org.springframework.transaction.annotation.Transactional public void assignRole(long id,String role) {
        if(!permissions.active(role))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown or disabled role");
        // Serialize role assignment so concurrent requests cannot remove all administrators.
        var users=db.queryForList("SELECT id,role FROM app_user ORDER BY id FOR UPDATE");
        var target=users.stream().filter(x->((Number)x.get("id")).longValue()==id).findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"User not found"));
        if(target.get("role").equals("ADMIN") && !role.equals("ADMIN") && users.stream().filter(x->x.get("role").equals("ADMIN")).count()==1)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Cannot remove the last administrator");
        db.update("UPDATE app_user SET role=? WHERE id=?",role,id);
    }
}
