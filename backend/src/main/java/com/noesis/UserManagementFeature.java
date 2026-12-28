package com.noesis;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.ArrayList;
import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.util.Properties;
import org.mindrot.jbcrypt.BCrypt;

class UserManagementFeature extends AuthFeature {
  protected void users(HttpExchange ex, Auth auth) throws IOException, SQLException {
    admin(auth); ensureAssignments(); ensureUserLockout(); ensurePlatformAccess(); ensureUserSetup();
    List<Map<String,Object>> results = db.rows("""
        SELECT u.id, u.username, u.email, u.full_name, u.role, u.is_active, u.avatar_url, u.last_login,
          u.run_count, u.suites_created, u.scripts_registered, u.created_at,
          u.failed_login_attempts, u.is_locked, u.locked_at, u.unlocked_at,
          %s AS platform_access,
          COALESCE(sa_counts.assigned_script_count, 0)::int AS assigned_script_count,
          COALESCE((SELECT jsonb_object_agg(e.platform_id,e.platform_role) FROM platform_entitlements e WHERE e.user_id=u.id AND (e.expires_at IS NULL OR e.expires_at>NOW())), '{}'::jsonb) AS application_roles,
          u.password_setup_required
        FROM users u
        LEFT JOIN (SELECT user_id, COUNT(*)::int AS assigned_script_count FROM script_assignments GROUP BY user_id) sa_counts ON sa_counts.user_id = u.id
        ORDER BY u.created_at DESC
        """.formatted(EFFECTIVE_PLATFORM_ACCESS));
    send(ex, 200, results);
  }

  protected void createUser(HttpExchange ex, Auth auth) throws IOException, SQLException {
    admin(auth); ensurePlatformAccess(); ensureUserSetup(); Map<String, Object> body = body(ex);
    String username = str(body.get("username")), password = str(body.get("password")), fullName = str(body.get("fullName"));
    boolean invite = Boolean.TRUE.equals(body.get("sendInvite"));
    if (username.isBlank() || (!invite && password.isBlank()) || fullName.isBlank()) throw new ApiException(400, "Username, full name, and an invitation or initial password are required.");
    if (invite && !mailConfigured()) throw new ApiException(503, "Account invitations require email delivery. Configure SMTP and MAIL_ENABLED first.");
    String initialPassword = invite ? randomToken() : password;
    Map<String, Object> created = db.one("INSERT INTO users (username, email, password_hash, full_name, role, is_active, avatar_url, platform_access, password_setup_required) VALUES (?, ?, ?, ?, ?::user_role, ?, ?, ?::text[], ?) RETURNING id",
        username, body.get("email"), BCrypt.hashpw(initialPassword, BCrypt.gensalt(12)), fullName, body.getOrDefault("role", "tester"), body.getOrDefault("isActive", true), body.get("avatarUrl"), textArray(body.getOrDefault("platformAccess", List.of())), invite);
    int id = intValue(created.get("id"), 0);
    saveApplicationRoles(id, body.get("applicationRoles"), auth.userId);
    if (invite) {
      try { issueSetupLink(id, str(body.get("email")), "Welcome to NOESIS Manager", "Complete your account setup"); }
      catch(ApiException e) { db.update("DELETE FROM users WHERE id=?",id); throw e; }
    }
    userAudit(auth, id, "user.created", "Created user account", Map.of("role", str(body.getOrDefault("role", "tester")), "applications", body.getOrDefault("platformAccess", List.of())));
    send(ex, 201, Map.of("message", invite ? "User created and invitation email sent." : "User created successfully.", "userId", id));
  }

  protected void updateUser(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); ensurePlatformAccess(); ensureUserSetup(); Map<String, Object> body = body(ex);
    String access = body.containsKey("platformAccess") ? textArray(body.get("platformAccess")) : null;
    try (var connection = db.connection()) {
      connection.setAutoCommit(false);
      try (var update = connection.prepareStatement("""
          UPDATE users SET full_name=?, email=?, role=?::user_role, is_active=?, avatar_url=? WHERE id=?
          """)) {
        db.bind(update, new Object[]{body.get("fullName"), body.get("email"), body.get("role"), body.get("isActive"), body.get("avatarUrl"), id});
        if (update.executeUpdate() == 0) throw new ApiException(404, "User not found.");
        if (access != null) {
          try (var direct = connection.prepareStatement("""
              UPDATE users u SET platform_access=ARRAY(
                SELECT choice FROM unnest(?::text[]) AS apps(choice)
                WHERE choice=ANY(u.platform_access) OR NOT EXISTS (
                  SELECT 1 FROM platform_entitlements e WHERE e.user_id=u.id AND e.platform_id=choice
                    AND (e.expires_at IS NULL OR e.expires_at>NOW())
                )
              ) WHERE u.id=?
              """);
              var revoke = connection.prepareStatement("""
                  DELETE FROM platform_entitlements WHERE user_id=? AND NOT (platform_id=ANY(?::text[]))
                  """)) {
            direct.setString(1, access);
            direct.setInt(2, id);
            direct.executeUpdate();
            revoke.setInt(1, id);
            revoke.setString(2, access);
            revoke.executeUpdate();
          }
          saveApplicationRoles(connection, id, body.get("applicationRoles"), auth.userId);
        }
        connection.commit();
      } catch (SQLException | RuntimeException e) {
        connection.rollback();
        throw e;
      }
    }
    userAudit(auth, id, "user.updated", "Updated account details, role, or application access", Map.of("applications", body.getOrDefault("platformAccess", List.of())));
    send(ex, 200, message("User updated successfully."));
  }

  protected void lockUser(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); boolean locked = Boolean.TRUE.equals(body(ex).get("isLocked"));
    if (locked && id == auth.userId) throw new ApiException(400, "You cannot lock your own account.");
    int rows = locked ? db.update("UPDATE users SET is_locked = TRUE, failed_login_attempts = 3, locked_at = NOW(), locked_by = ? WHERE id = ?", auth.userId, id)
        : db.update("UPDATE users SET is_locked = FALSE, failed_login_attempts = 0, unlocked_at = NOW(), unlocked_by = ? WHERE id = ?", auth.userId, id);
    if (rows == 0) throw new ApiException(404, "User not found.");
    userAudit(auth, id, locked ? "user.locked" : "user.unlocked", locked ? "Locked account" : "Unlocked account", Map.of());
    send(ex, 200, message("User " + (locked ? "locked" : "unlocked") + " successfully."));
  }

  protected void deleteUser(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); if (id == auth.userId) throw new ApiException(400, "You cannot delete your own account.");
    Map<String,Object> target=db.one("SELECT username FROM users WHERE id=?",id);
    if(target!=null) userAudit(auth,id,"user.deleted","Deleted user account: "+str(target.get("username")),Map.of());
    db.update("DELETE FROM users WHERE id = ?", id); send(ex, 204, null);
  }

  protected void userHistory(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); send(ex, 200, db.rows("SELECT id,timestamp,action,status,message,username,metadata FROM app_logs WHERE module='users' AND (metadata->>'targetUserId')=? ORDER BY timestamp DESC LIMIT 100", String.valueOf(id)));
  }

  protected void inviteUser(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); ensureUserSetup(); Map<String,Object> user=db.one("SELECT email FROM users WHERE id=?",id);
    if(user==null) throw new ApiException(404,"User not found.");
    issueSetupLink(id,str(user.get("email")),"NOESIS Manager account setup","Set or reset your password");
    userAudit(auth,id,"user.invite_sent","Sent account setup or password reset email",Map.of());
    send(ex,200,message("Account setup email sent."));
  }

  protected void completeSetup(HttpExchange ex) throws IOException, SQLException {
    ensureUserSetup(); Map<String,Object> b=body(ex); String token=str(b.get("token")),password=str(b.get("password"));
    if(token.isBlank()||password.length()<8) throw new ApiException(400,"Use a valid setup link and a password of at least 8 characters.");
    String hash=sha256(token); int changed=0;
    try(var c=db.connection()) {
      c.setAutoCommit(false);
      try(var consume=c.prepareStatement("UPDATE user_setup_tokens SET used_at=NOW() WHERE token_hash=? AND expires_at>NOW() AND used_at IS NULL RETURNING user_id")) {
        consume.setString(1,hash); try(var rows=consume.executeQuery()) { if(rows.next()) { try(var update=c.prepareStatement("UPDATE users SET password_hash=?,password_setup_required=FALSE WHERE id=?")) { db.bind(update,new Object[]{BCrypt.hashpw(password,BCrypt.gensalt(12)),rows.getInt(1)}); changed=update.executeUpdate(); } } }
        if(changed==0) throw new ApiException(400,"This setup link is invalid or expired. Request a new link."); c.commit();
      } catch(SQLException|RuntimeException e) { c.rollback(); throw e; }
    }
    Map<String,Object> completed=db.one("SELECT id,username FROM users WHERE id=(SELECT user_id FROM user_setup_tokens WHERE token_hash=?)",hash);
    if(completed!=null) db.update("INSERT INTO app_logs(severity,module,action,status,message,user_id,username,metadata) VALUES('INFO','users','user.password_setup','success','User completed password setup',?,?::varchar,?::jsonb)",completed.get("id"),completed.get("username"),"{\"targetUserId\":"+completed.get("id")+"}");
    send(ex,200,message("Password set successfully. You can now sign in."));
  }

  protected void requestSetup(HttpExchange ex) throws IOException, SQLException {
    ensureUserSetup(); String email=str(body(ex).get("email"));
    if(!email.isBlank() && mailConfigured()) { Map<String,Object> u=db.one("SELECT id,email FROM users WHERE LOWER(email)=LOWER(?) AND is_active=TRUE",email); if(u!=null) try { issueSetupLink(intValue(u.get("id"),0),str(u.get("email")),"NOESIS Manager password reset","Reset your password"); } catch(ApiException ignored) {} }
    send(ex,200,message("If an active account matches that email, a password reset link has been sent."));
  }

  protected void ensureUserSetup() {
    try { db.update("ALTER TABLE users ADD COLUMN IF NOT EXISTS password_setup_required BOOLEAN NOT NULL DEFAULT FALSE"); } catch(Exception ignored) {}
    try { db.update("CREATE TABLE IF NOT EXISTS user_setup_tokens (id BIGSERIAL PRIMARY KEY,user_id INT NOT NULL REFERENCES users(id) ON DELETE CASCADE,token_hash CHAR(64) NOT NULL UNIQUE,expires_at TIMESTAMP NOT NULL,used_at TIMESTAMP,created_at TIMESTAMP NOT NULL DEFAULT NOW())"); } catch(Exception ignored) {}
  }
  private boolean mailConfigured() { return Boolean.parseBoolean(env.value("MAIL_ENABLED","false")) && !env.value("SMTP_HOST","").isBlank() && !env.value("SMTP_USER","").isBlank() && !env.value("SMTP_PASSWORD","").isBlank() && !env.value("MAIL_FROM",env.value("SMTP_USER","")).isBlank(); }
  private String randomToken() { byte[] b=new byte[32]; new SecureRandom().nextBytes(b); return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
  private String sha256(String s) { try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))); } catch(Exception e) { throw new IllegalStateException(e); } }
  private void issueSetupLink(int id,String email,String subject,String title) throws SQLException {
    if(email.isBlank()) throw new ApiException(400,"A work email is required for invitation and reset links.");
    if(!mailConfigured()) throw new ApiException(503,"Email delivery is not configured. Set SMTP settings and MAIL_ENABLED.");
    String token=randomToken(); db.update("UPDATE user_setup_tokens SET used_at=NOW() WHERE user_id=? AND used_at IS NULL",id);
    db.update("INSERT INTO user_setup_tokens(user_id,token_hash,expires_at) VALUES(?,?,NOW()+INTERVAL '24 hours')",id,sha256(token));
    String base=env.value("NOESIS_PUBLIC_URL","http://localhost:4200").replaceAll("/+$","");
    String link=base+"/account-setup?token="+token;
    String html="<div style='font-family:Arial,sans-serif;max-width:560px;margin:auto;color:#14213d'><h2>"+escapeHtml(title)+"</h2><p>Use this secure link within 24 hours to set your password.</p><p><a style='display:inline-block;background:#3478f6;color:white;padding:12px 18px;border-radius:6px;text-decoration:none' href='"+escapeHtml(link)+"'>Set password</a></p><p>If you did not expect this email, you can ignore it.</p></div>";
    try { sendUserMail(email,subject,html); } catch(MessagingException e) { db.update("DELETE FROM user_setup_tokens WHERE token_hash=?",sha256(token)); throw new ApiException(503,"Could not send account email. Check SMTP settings and try again."); }
  }
  private String escapeHtml(String s) { return (s==null?"":s).replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;"); }
  private void sendUserMail(String email,String subject,String html) throws MessagingException {
    Properties p=new Properties(); p.put("mail.smtp.auth","true"); p.put("mail.smtp.host",env.value("SMTP_HOST","")); p.put("mail.smtp.port",env.value("SMTP_PORT","587"));
    boolean secure=Boolean.parseBoolean(env.value("SMTP_SECURE","false")); p.put("mail.smtp.starttls.enable",String.valueOf(!secure)); p.put("mail.smtp.ssl.enable",String.valueOf(secure));
    Session session=Session.getInstance(p,new Authenticator(){ @Override protected PasswordAuthentication getPasswordAuthentication(){return new PasswordAuthentication(env.value("SMTP_USER",""),env.value("SMTP_PASSWORD",""));}});
    MimeMessage m=new MimeMessage(session); m.setFrom(new InternetAddress(env.value("MAIL_FROM",env.value("SMTP_USER","")))); m.setRecipient(Message.RecipientType.TO,new InternetAddress(email)); m.setSubject(subject,java.nio.charset.StandardCharsets.UTF_8.name()); m.setContent(html,"text/html; charset=UTF-8"); Transport.send(m);
  }
  private void userAudit(Auth auth,int target,String action,String detail,Map<String,Object> metadata) throws SQLException {
    Map<String,Object> data=new java.util.LinkedHashMap<>(metadata); data.put("targetUserId",target);
    String json; try { json=JSON.writeValueAsString(data); } catch(java.io.IOException e) { throw new SQLException("Could not serialize user audit details",e); }
    db.update("INSERT INTO app_logs(severity,module,action,status,message,user_id,username,metadata) VALUES('INFO','users',?,'success',?,?,?,?::jsonb)",action,detail,auth.userId,auth.username,json);
  }
  private void saveApplicationRoles(int userId,Object value,int actor) throws SQLException { try(var c=db.connection()){ saveApplicationRoles(c,userId,value,actor); } }
  private void saveApplicationRoles(java.sql.Connection c,int userId,Object value,int actor) throws SQLException {
    if(!(value instanceof Map<?,?> roles)) return;
    try(var upsert=c.prepareStatement("INSERT INTO platform_entitlements(user_id,platform_id,platform_role,granted_by) VALUES(?,?,?,?) ON CONFLICT(user_id,platform_id) DO UPDATE SET platform_role=EXCLUDED.platform_role,granted_by=EXCLUDED.granted_by")) {
      for(var entry:roles.entrySet()) { String platform=str(entry.getKey()), role=str(entry.getValue()); if(!PLATFORM_IDS.contains(platform)||!List.of("admin","tester","viewer").contains(role)) throw new ApiException(400,"Choose a valid role for each application."); upsert.setInt(1,userId);upsert.setString(2,platform);upsert.setString(3,role);upsert.setInt(4,actor);upsert.addBatch(); }
      upsert.executeBatch();
    }
  }

  private String textArray(Object value) {
    if (!(value instanceof List<?> list)) throw new ApiException(400, "Choose applications from the access list.");
    var selected = new LinkedHashSet<String>();
    for (Object item : list) {
      if (!(item instanceof String platform) || !PLATFORM_IDS.contains(platform))
        throw new ApiException(400, "Unknown application in the access list.");
      selected.add(platform);
    }
    return "{" + String.join(",", selected) + "}";
  }
}
