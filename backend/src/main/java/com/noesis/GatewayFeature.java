package com.noesis;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

class GatewayFeature extends NotificationFeature {
  protected void ensureGatewaySchema() {
    ensurePlatformAccess();
    try { db.update("""
      CREATE TABLE IF NOT EXISTS gateway_platforms (
        id VARCHAR(50) PRIMARY KEY, name VARCHAR(100) NOT NULL, description TEXT,
        status VARCHAR(20) NOT NULL DEFAULT 'operational', maintenance_message TEXT,
        expected_restore_at TIMESTAMP, updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
      )
      """); } catch (Exception ignored) {}
    try { db.update("""
      INSERT INTO gateway_platforms (id,name,description) VALUES
      ('test-automation','Test Automation','Execute, monitor, and manage ST automation scripts and suites.'),
      ('csd-studio','CSD Studio','Generate and manage consistent, compliant CSD deliverables.'),
      ('tenant-provisioning','Tenant Provisioning','Create, configure, and track customer tenant environments.')
      ON CONFLICT (id) DO NOTHING
      """); } catch (Exception ignored) {}
    try { db.update("""
      CREATE TABLE IF NOT EXISTS gateway_preferences (
        user_id INT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        favorites TEXT[] NOT NULL DEFAULT '{}', active_environment VARCHAR(30) NOT NULL DEFAULT 'uat',
        recent_platform VARCHAR(50), updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
      )
      """); } catch (Exception ignored) {}
    try { db.update("""
      CREATE TABLE IF NOT EXISTS platform_entitlements (
        id SERIAL PRIMARY KEY, user_id INT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        platform_id VARCHAR(50) NOT NULL, platform_role VARCHAR(30) NOT NULL DEFAULT 'viewer',
        environments TEXT[] NOT NULL DEFAULT ARRAY['development','uat'], expires_at TIMESTAMP,
        granted_by INT REFERENCES users(id) ON DELETE SET NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
        UNIQUE(user_id, platform_id)
      )
      """); } catch (Exception ignored) {}
    try { db.update("""
      CREATE TABLE IF NOT EXISTS gateway_access_requests (
        id SERIAL PRIMARY KEY, user_id INT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        platform_id VARCHAR(50) NOT NULL, requested_role VARCHAR(30) NOT NULL DEFAULT 'viewer',
        environments TEXT[] NOT NULL DEFAULT ARRAY['uat'], justification TEXT NOT NULL,
        temporary_until TIMESTAMP, status VARCHAR(20) NOT NULL DEFAULT 'pending',
        reviewed_by INT REFERENCES users(id) ON DELETE SET NULL, review_note TEXT,
        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, reviewed_at TIMESTAMP
      )
      """); } catch (Exception ignored) {}
    try { db.update("""
      CREATE TABLE IF NOT EXISTS gateway_announcements (
        id SERIAL PRIMARY KEY, title VARCHAR(200) NOT NULL, message TEXT NOT NULL,
        severity VARCHAR(20) NOT NULL DEFAULT 'info', platform_id VARCHAR(50), role_target VARCHAR(30),
        starts_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, ends_at TIMESTAMP, is_active BOOLEAN DEFAULT TRUE,
        created_by INT REFERENCES users(id) ON DELETE SET NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
      )
      """); } catch (Exception ignored) {}
    try { db.update("""
      CREATE TABLE IF NOT EXISTS gateway_audit (
        id BIGSERIAL PRIMARY KEY, user_id INT REFERENCES users(id) ON DELETE SET NULL,
        action VARCHAR(100) NOT NULL, platform_id VARCHAR(50), environment VARCHAR(30),
        details JSONB DEFAULT '{}'::jsonb, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
      )
      """); } catch (Exception ignored) {}
    try { db.update("""
      CREATE TABLE IF NOT EXISTS gateway_access_templates (
        id SERIAL PRIMARY KEY, name VARCHAR(100) UNIQUE NOT NULL, description TEXT,
        entitlements JSONB NOT NULL DEFAULT '[]'::jsonb, created_by INT REFERENCES users(id) ON DELETE SET NULL,
        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
      )
      """); } catch (Exception ignored) {}
  }

  protected void gatewayPublic(HttpExchange ex) throws IOException, SQLException {
    ensureGatewaySchema();
    send(ex, 200, Map.of(
      "platforms", db.rows("SELECT id,name,description,status,maintenance_message,expected_restore_at,updated_at FROM gateway_platforms ORDER BY CASE id WHEN 'test-automation' THEN 1 WHEN 'csd-studio' THEN 2 ELSE 3 END"),
      "announcements", db.rows("SELECT id,title,message,severity,platform_id,starts_at,ends_at FROM gateway_announcements WHERE is_active=TRUE AND starts_at<=NOW() AND (ends_at IS NULL OR ends_at>NOW()) ORDER BY created_at DESC LIMIT 5"),
      "sso", Map.of("enabled", !env.value("SSO_AUTH_URL", "").isBlank(), "provider", env.value("SSO_PROVIDER", "Microsoft Entra ID"), "authUrl", env.value("SSO_AUTH_URL", "")),
      "mfaAvailable", Boolean.parseBoolean(env.value("MFA_ENABLED", "true"))
    ));
  }

  protected void gateway(HttpExchange ex, Auth auth) throws IOException, SQLException {
    ensureGatewaySchema();
    Map<String,Object> prefs = db.one("SELECT favorites,active_environment,recent_platform FROM gateway_preferences WHERE user_id=?", auth.userId);
    if (prefs == null) prefs = Map.of("favorites", List.of(), "activeEnvironment", "uat", "recentPlatform", "");
    List<Map<String,Object>> access = db.rows("""
      SELECT p.id,p.name,p.description,p.status,p.maintenance_message,p.expected_restore_at,
        COALESCE(e.platform_role, CASE WHEN u.role='admin' THEN 'admin' ELSE u.role::text END) AS platform_role,
        CASE WHEN p.id=ANY(u.platform_access) THEN ARRAY['development','uat','production']::text[]
             ELSE e.environments END AS environments,e.expires_at
      FROM gateway_platforms p CROSS JOIN users u
      LEFT JOIN platform_entitlements e ON e.user_id=u.id AND e.platform_id=p.id AND (e.expires_at IS NULL OR e.expires_at>NOW())
      WHERE u.id=? AND (p.id=ANY(u.platform_access) OR e.id IS NOT NULL)
      ORDER BY CASE p.id WHEN 'test-automation' THEN 1 WHEN 'csd-studio' THEN 2 ELSE 3 END
      """, auth.userId);
    audit(auth.userId,"gateway.view",null,null,Map.of());
    send(ex,200,Map.of("platforms",access,"preferences",prefs,"requests",db.rows("SELECT id,platform_id,requested_role,status,created_at,review_note FROM gateway_access_requests WHERE user_id=? ORDER BY created_at DESC",auth.userId),"announcements",db.rows("SELECT id,title,message,severity,platform_id FROM gateway_announcements WHERE is_active=TRUE AND starts_at<=NOW() AND (ends_at IS NULL OR ends_at>NOW()) ORDER BY created_at DESC LIMIT 5")));
  }

  protected void switchGatewayContext(HttpExchange ex, Auth auth) throws IOException, SQLException {
    ensureGatewaySchema(); Map<String,Object>b=body(ex); String platform=str(b.get("platform")), environment=str(b.getOrDefault("environment","uat"));
    if(!validPlatform(platform)||!List.of("development","uat","production").contains(environment)) throw new ApiException(400,"Invalid application context.");
    if (!hasPlatformAccess(auth.userId, platform, environment))
      throw new ApiException(403,"You do not have access to this application environment.");
    db.update("INSERT INTO gateway_preferences(user_id,active_environment,recent_platform) VALUES(?,?,?) ON CONFLICT(user_id) DO UPDATE SET active_environment=EXCLUDED.active_environment,recent_platform=EXCLUDED.recent_platform,updated_at=NOW()",auth.userId,environment,platform);
    audit(auth.userId,"context.switch",platform,environment,Map.of());
    String role=applicationRole(auth.userId,platform);
    send(ex,200,Map.of("token",jwt.create(auth.userId,role,platform,environment),"platform",platform,"environment",environment,"role",role));
  }
  protected void gatewayPreferences(HttpExchange ex, Auth auth) throws IOException, SQLException {
    ensureGatewaySchema(); Map<String,Object> body=body(ex);
    String environment=str(body.getOrDefault("activeEnvironment","uat"));
    if (!List.of("development","uat","production").contains(environment)) throw new ApiException(400,"Invalid environment.");
    String favorites=arrayLiteral(body.get("favorites")); String recent=blankNull(body.get("recentPlatform")) == null ? null : str(body.get("recentPlatform"));
    db.update("INSERT INTO gateway_preferences(user_id,favorites,active_environment,recent_platform) VALUES(?,?::text[],?,?) ON CONFLICT(user_id) DO UPDATE SET favorites=EXCLUDED.favorites,active_environment=EXCLUDED.active_environment,recent_platform=EXCLUDED.recent_platform,updated_at=NOW()",auth.userId,favorites,environment,recent);
    audit(auth.userId,"gateway.preferences",recent,environment,Map.of()); send(ex,200,message("Gateway preferences updated."));
  }

  protected void accessRequests(HttpExchange ex, Auth auth) throws IOException, SQLException {
    ensureGatewaySchema();
    if ("admin".equals(auth.role)) send(ex,200,db.rows("SELECT r.*,u.username,u.full_name FROM gateway_access_requests r JOIN users u ON u.id=r.user_id ORDER BY CASE r.status WHEN 'pending' THEN 0 ELSE 1 END,r.created_at DESC"));
    else send(ex,200,db.rows("SELECT * FROM gateway_access_requests WHERE user_id=? ORDER BY created_at DESC",auth.userId));
  }

  protected void createAccessRequest(HttpExchange ex, Auth auth) throws IOException, SQLException {
    ensureGatewaySchema(); Map<String,Object> b=body(ex); String platform=str(b.get("platformId")), reason=str(b.get("justification"));
    if (!validPlatform(platform) || reason.length()<10) throw new ApiException(400,"Platform and a meaningful justification are required.");
    String role=str(b.getOrDefault("requestedRole","viewer"));
    if (!List.of("admin","tester","viewer").contains(role)) throw new ApiException(400,"Choose a valid role.");
    List<String> environments=b.containsKey("environments") ? stringList(b.get("environments")) : List.of("uat");
    if (environments.isEmpty() || !List.of("development","uat","production").containsAll(environments)) throw new ApiException(400,"Choose a valid environment.");
    if (db.one("SELECT id FROM gateway_access_requests WHERE user_id=? AND platform_id=? AND status='pending'",auth.userId,platform)!=null)
      throw new ApiException(409,"You already have a pending request for this application.");
    Map<String,Object> row=db.one("INSERT INTO gateway_access_requests(user_id,platform_id,requested_role,environments,justification,temporary_until) VALUES(?,?,?,?::text[],?,?::timestamp) RETURNING id",auth.userId,platform,role,arrayLiteral(environments),reason,blankNull(b.get("temporaryUntil")));
    audit(auth.userId,"access.request",platform,null,Map.of("requestId",row.get("id")));
    for (var reviewer : db.rows("SELECT id FROM users WHERE role='admin' AND is_active"))
      notifyUser(intValue(reviewer.get("id"),0),"info","Access request waiting",auth.username+" requested "+role+" access to "+platformName(platform)+".","pi pi-key","Access","/gateway-admin");
    send(ex,201,Map.of("message","Access request submitted.","id",row.get("id")));
  }

  protected void reviewAccessRequest(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); ensureGatewaySchema(); Map<String,Object>b=body(ex); String status=str(b.get("status"));
    if (!List.of("approved","rejected").contains(status)) throw new ApiException(400,"Status must be approved or rejected.");
    Map<String,Object> r=db.one("SELECT user_id,platform_id,requested_role FROM gateway_access_requests WHERE id=?",id); if(r==null) throw new ApiException(404,"Request not found.");
    // The decision and the access it grants are saved together, so a request can never read "approved" without access.
    try (var connection=db.connection()) {
      connection.setAutoCommit(false);
      try (var decide=connection.prepareStatement("""
              UPDATE gateway_access_requests SET status=?,reviewed_by=?,review_note=?,reviewed_at=NOW() WHERE id=? AND status='pending'
              """);
          var grant=connection.prepareStatement("""
              INSERT INTO platform_entitlements(user_id,platform_id,platform_role,environments,expires_at,granted_by)
              SELECT user_id,platform_id,requested_role,environments,temporary_until,? FROM gateway_access_requests WHERE id=?
              ON CONFLICT(user_id,platform_id) DO UPDATE SET platform_role=EXCLUDED.platform_role,
                environments=EXCLUDED.environments,expires_at=EXCLUDED.expires_at,granted_by=EXCLUDED.granted_by
              """)) {
        db.bind(decide,new Object[]{status,auth.userId,b.get("reviewNote"),id});
        if (decide.executeUpdate()==0) throw new ApiException(409,"This request was already reviewed.");
        if ("approved".equals(status)) {
          grant.setInt(1,auth.userId);
          grant.setInt(2,id);
          grant.executeUpdate();
        }
        connection.commit();
      } catch (SQLException|RuntimeException e) {
        connection.rollback();
        throw e;
      }
    }
    boolean approved="approved".equals(status);
    notifyUser(intValue(r.get("userId"),0),approved?"success":"warn","Access request "+status,
        "Your request for "+str(r.get("requestedRole"))+" access to "+platformName(str(r.get("platformId")))+" was "+status+".",
        approved?"pi pi-check":"pi pi-times","Access","/my-apps");
    audit(auth.userId,"access."+status,str(r.get("platformId")),null,Map.of("requestId",id,"userId",r.get("userId"))); send(ex,200,message("Access request "+status+"."));
  }

  private String platformName(String id) {
    return switch (id) { case "test-automation" -> "Test Automation"; case "csd-studio" -> "CSD Studio"; default -> "Tenant Provisioning"; };
  }

  protected void gatewayAdmin(HttpExchange ex, Auth auth) throws IOException, SQLException {
    admin(auth); ensureGatewaySchema(); Map<String,Object> out=new LinkedHashMap<>();
    out.put("platforms",db.rows("SELECT * FROM gateway_platforms ORDER BY name")); out.put("requests",db.rows("SELECT r.*,u.username,u.full_name FROM gateway_access_requests r JOIN users u ON u.id=r.user_id ORDER BY r.created_at DESC LIMIT 100"));
    out.put("announcements",db.rows("SELECT * FROM gateway_announcements ORDER BY created_at DESC LIMIT 50")); out.put("templates",db.rows("SELECT * FROM gateway_access_templates ORDER BY name")); out.put("audit",db.rows("SELECT a.*,u.username FROM gateway_audit a LEFT JOIN users u ON u.id=a.user_id ORDER BY a.created_at DESC LIMIT 100"));
    out.put("analytics",db.one("SELECT COUNT(DISTINCT user_id)::int AS active_users,COUNT(*) FILTER(WHERE action='gateway.view')::int AS gateway_views,COUNT(*) FILTER(WHERE action='access.request')::int AS access_requests FROM gateway_audit WHERE created_at>NOW()-INTERVAL '30 days'")); send(ex,200,out);
  }

  protected void updatePlatform(HttpExchange ex, Auth auth) throws IOException, SQLException { admin(auth); ensureGatewaySchema(); Map<String,Object>b=body(ex);String id=str(b.get("id")),status=str(b.get("status"));if(!validPlatform(id)||!List.of("operational","degraded","maintenance","unavailable").contains(status))throw new ApiException(400,"Invalid platform or status.");db.update("UPDATE gateway_platforms SET status=?,maintenance_message=?,expected_restore_at=?::timestamp,updated_at=NOW() WHERE id=?",status,b.get("maintenanceMessage"),blankNull(b.get("expectedRestoreAt")),id);audit(auth.userId,"platform.status",id,null,Map.of("status",status));send(ex,200,message("Platform status updated.")); }
  protected void createAnnouncement(HttpExchange ex, Auth auth) throws IOException, SQLException { admin(auth);ensureGatewaySchema();Map<String,Object>b=body(ex);db.update("INSERT INTO gateway_announcements(title,message,severity,platform_id,role_target,ends_at,created_by) VALUES(?,?,?,?,?,?::timestamp,?)",b.get("title"),b.get("message"),b.getOrDefault("severity","info"),blankNull(b.get("platformId")),blankNull(b.get("roleTarget")),blankNull(b.get("endsAt")),auth.userId);audit(auth.userId,"announcement.create",str(b.get("platformId")),null,Map.of());send(ex,201,message("Announcement published.")); }
  protected void createAccessTemplate(HttpExchange ex, Auth auth) throws IOException, SQLException { admin(auth);ensureGatewaySchema();Map<String,Object>b=body(ex);db.update("INSERT INTO gateway_access_templates(name,description,entitlements,created_by) VALUES(?,?,?::jsonb,?) ON CONFLICT(name) DO UPDATE SET description=EXCLUDED.description,entitlements=EXCLUDED.entitlements",b.get("name"),b.get("description"),JSON.writeValueAsString(b.getOrDefault("entitlements",List.of())),auth.userId);send(ex,201,message("Access template saved.")); }

  private void audit(int userId,String action,String platform,String environment,Map<String,Object> details){try{db.update("INSERT INTO gateway_audit(user_id,action,platform_id,environment,details) VALUES(?,?,?,?,?::jsonb)",userId,action,platform,environment,JSON.writeValueAsString(details));}catch(Exception ignored){}}
  private boolean validPlatform(String p){return PLATFORM_IDS.contains(p);}
  private String arrayLiteral(Object value){if(!(value instanceof List<?> l)||l.isEmpty())return "{}";return "{"+l.stream().map(Object::toString).filter(v->v.matches("[a-zA-Z0-9_-]+" )).reduce((a,b)->a+","+b).orElse("")+"}";}
}
