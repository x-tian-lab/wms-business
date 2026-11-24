package local.wms;

import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Permissions {
    public static final List<String> CATALOG=List.of("dashboard.read","masters.read","masters.write","inventory.read","documents.read","documents.write","documents.approve","alerts.read","agent.use","users.manage","roles.manage","menus.manage");
    public static final List<String> MENU_IDS=List.of("dashboard","masters","inventory","documents","alerts","agent","users","roles","menus");
    private final JdbcTemplate db;
    public Permissions(JdbcTemplate db) {this.db=db;}
    public record Role(@Pattern(regexp="[A-Z][A-Z0-9_]{1,19}") @NotNull String code,@NotBlank @Size(max=100) String name,boolean active,@NotNull Set<String> permissions) {}
    public record Menu(@NotBlank @Size(max=100) String label,@NotBlank String permissionKey,int sortOrder,boolean active) {}
    @PostConstruct void seed() {
        seedRole("ADMIN","系统管理员",new HashSet<>(CATALOG));
        seedRole("OPERATOR","仓管员",Set.of("dashboard.read","masters.read","masters.write","inventory.read","documents.read","documents.write","alerts.read","agent.use"));
        seedRole("VIEWER","只读用户",Set.of("dashboard.read","masters.read","inventory.read","documents.read","alerts.read","agent.use"));
        seedRole("AUDITOR","审核员",Set.of("dashboard.read","masters.read","inventory.read","documents.read","documents.approve","alerts.read"));
        String[] labels={"总览","基础资料","库存与流水","业务单据","库存预警","仓储 Agent","用户权限","角色权限","菜单配置"};
        String[] keys={"dashboard.read","masters.read","inventory.read","documents.read","alerts.read","agent.use","users.manage","roles.manage","menus.manage"};
        for(int i=0;i<MENU_IDS.size();i++) if(db.queryForObject("SELECT COUNT(*) FROM app_menu WHERE id=?",Long.class,MENU_IDS.get(i))==0)
            db.update("INSERT INTO app_menu(id,label,permission_key,sort_order) VALUES(?,?,?,?)",MENU_IDS.get(i),labels[i],keys[i],i*10);
    }
    private void seedRole(String code,String name,Set<String> permissions) {
        if(db.queryForObject("SELECT COUNT(*) FROM app_role WHERE code=?",Long.class,code)>0)return;
        db.update("INSERT INTO app_role(code,name) VALUES(?,?)",code,name);
        for(String p:permissions) db.update("INSERT INTO role_permission(role_code,permission_key) VALUES(?,?)",code,p);
    }
    public boolean active(String role) {return db.queryForObject("SELECT COUNT(*) FROM app_role WHERE code=? AND active=TRUE",Long.class,role)>0;}
    public List<String> forRole(String role) {
        return role.equals("ADMIN")?CATALOG:db.queryForList("SELECT permission_key FROM role_permission WHERE role_code=? ORDER BY permission_key",String.class,role);
    }
    public List<Map<String,Object>> menus(String role) {
        Set<String> allowed=new HashSet<>(forRole(role));
        return db.queryForList("SELECT id,label,permission_key,sort_order,active FROM app_menu WHERE active=TRUE ORDER BY sort_order,id").stream().filter(m->allowed.contains(m.get("permission_key").toString())).toList();
    }
    public List<Map<String,Object>> allMenus() {return db.queryForList("SELECT * FROM app_menu ORDER BY sort_order,id");}
    public List<Map<String,Object>> roles() {
        var rows=db.queryForList("SELECT * FROM app_role ORDER BY code");for(var row:rows)row.put("permissions",forRole(row.get("code").toString()));return rows;
    }
    @Transactional public void saveRole(Role role,boolean create) {
        if(!CATALOG.containsAll(role.permissions()))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown permission");
        if(role.code().equals("ADMIN"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Built-in ADMIN role is protected");
        if(create)db.update("INSERT INTO app_role(code,name,active) VALUES(?,?,?)",role.code(),role.name(),role.active());
        else if(db.update("UPDATE app_role SET name=?,active=? WHERE code=?",role.name(),role.active(),role.code())!=1)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Role not found");
        db.update("DELETE FROM role_permission WHERE role_code=?",role.code());
        for(String p:role.permissions())db.update("INSERT INTO role_permission(role_code,permission_key) VALUES(?,?)",role.code(),p);
    }
    @Transactional public void deleteRole(String code) {
        if(Set.of("ADMIN","OPERATOR","VIEWER","AUDITOR").contains(code))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Built-in role cannot be deleted; edit permissions or disable it");
        if(db.queryForObject("SELECT COUNT(*) FROM app_user WHERE role=?",Long.class,code)>0)throw new ResponseStatusException(HttpStatus.CONFLICT,"Role is assigned to users");
        if(db.update("DELETE FROM app_role WHERE code=?",code)!=1)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Role not found");
        db.update("DELETE FROM role_permission WHERE role_code=?",code);
    }
    public void saveMenu(String id,Menu m) {
        if(!CATALOG.contains(m.permissionKey()) || !MENU_IDS.contains(id))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown menu or permission");
        if(Set.of("users","roles","menus").contains(id) && !m.permissionKey().equals(id+".manage"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Administration menu permission is fixed");
        if(!m.active() && id.equals("menus"))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Keep the menu administration entry available");
        db.update("UPDATE app_menu SET label=?,permission_key=?,sort_order=?,active=? WHERE id=?",m.label(),m.permissionKey(),m.sortOrder(),m.active(),id);
    }
}
