package com.noesis;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.sql.SQLException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.Map;
import org.mindrot.jbcrypt.BCrypt;

class AuthFeature extends BackendSupport {
  protected void login(HttpExchange ex) throws IOException, SQLException {
    Map<String, Object> body = body(ex);
    String username = str(body.get("username"));
    String password = str(body.get("password"));
    String platform = str(body.get("platform"));
    String environment = str(body.getOrDefault("environment", "uat"));
    if (username.isBlank() || password.isBlank()) throw new ApiException(400, "Username and password are required.");
    ensureUserLockout();
    ensureMfa();
    ensurePlatformAccess();
    Map<String, Object> user = db.one("SELECT * FROM users WHERE username = ? OR email = ?", username, username);
    if (user == null) throw new ApiException(401, "User does not exist.");
    if (Boolean.FALSE.equals(user.get("isActive"))) throw new ApiException(403, "This account has been disabled. Please contact an administrator.");
    if (Boolean.TRUE.equals(user.get("isLocked"))) throw new ApiException(423, "This account is locked. Please contact an administrator to unlock it.");
    if (!BCrypt.checkpw(password, str(user.get("passwordHash")))) {
      int failed = intValue(user.get("failedLoginAttempts"), 0) + 1;
      if (failed >= 3) {
        db.update("UPDATE users SET failed_login_attempts = ?, is_locked = TRUE, locked_at = NOW(), locked_by = NULL WHERE id = ?", failed, user.get("id"));
        throw new ApiException(423, "Account locked after 3 wrong password attempts. Please contact an administrator to unlock it.");
      }
      db.update("UPDATE users SET failed_login_attempts = ? WHERE id = ?", failed, user.get("id"));
      int left = 3 - failed;
      throw new ApiException(401, "Invalid credentials. " + left + " attempt" + (left == 1 ? "" : "s") + " remaining before lock.");
    }
    if (Boolean.TRUE.equals(user.get("passwordSetupRequired"))) throw new ApiException(403, "Complete the password setup from the link sent to your email before signing in.");
    if (Boolean.TRUE.equals(user.get("mfaEnabled"))) {
      String code = str(body.get("mfaCode"));
      if (code.isBlank()) throw new ApiException(428, "Multi-factor authentication code required.");
      if (!verifyTotp(str(user.get("mfaSecret")), code)) throw new ApiException(401, "Invalid authentication code.");
    }
    if (!platform.isBlank() && !hasPlatformAccess(intValue(user.get("id"), 0), platform, environment))
      throw new ApiException(403, "You do not have access to this application in the selected environment.");
    String sessionRole = str(user.get("role"));
    if (!platform.isBlank()) {
      Map<String,Object> entitlement=db.one("SELECT platform_role FROM platform_entitlements WHERE user_id=? AND platform_id=? AND (expires_at IS NULL OR expires_at>NOW())",user.get("id"),platform);
      if(entitlement!=null && !str(entitlement.get("platformRole")).isBlank()) sessionRole=str(entitlement.get("platformRole"));
    }
    db.update("UPDATE users SET last_login = NOW(), failed_login_attempts = 0, unlocked_at = NULL, unlocked_by = NULL WHERE id = ?", user.get("id"));
    Map<String, Object> publicUser = userDto(user);
    publicUser.put("role",sessionRole);
    publicUser.put("platformAccess", effectivePlatforms(intValue(user.get("id"), 0)));
    if ("tester".equals(user.get("role"))) {
      publicUser.put("assignedScriptCount", intValue(db.one("SELECT COUNT(*)::int AS count FROM script_assignments WHERE user_id = ?", user.get("id")).get("count"), 0));
    }
    send(ex, 200, Map.of("token", jwt.create(intValue(user.get("id"), 0), sessionRole, platform, environment), "user", publicUser, "platform", platform, "environment", environment));
  }

  protected void me(HttpExchange ex, Auth auth) throws IOException, SQLException {
    Map<String, Object> user = db.one("SELECT id, username, email, full_name, role, avatar_url, platform_access, is_locked, failed_login_attempts, last_login, created_at FROM users WHERE id = ?", auth.userId);
    if (user == null) throw new ApiException(404, "User not found.");
    Map<String, Object> out = userDto(user);
    out.put("platformAccess", effectivePlatforms(auth.userId));
    out.put("isLocked", user.get("isLocked"));
    out.put("failedLoginAttempts", user.get("failedLoginAttempts"));
    out.put("lastLogin", user.get("lastLogin"));
    out.put("createdAt", user.get("createdAt"));
    send(ex, 200, out);
  }

  private Object effectivePlatforms(int userId) throws SQLException {
    var result = db.one("SELECT " + EFFECTIVE_PLATFORM_ACCESS + " AS platform_access FROM users u WHERE u.id=?", userId);
    return result == null ? java.util.List.of() : result.get("platformAccess");
  }

  protected void renew(HttpExchange ex, Auth auth) throws IOException {
    send(ex, 200, Map.of("token", jwt.create(auth.userId, auth.role, auth.platform, auth.environment)));
  }

  protected void changePassword(HttpExchange ex, Auth auth) throws IOException, SQLException {
    Map<String, Object> body = body(ex);
    String current = str(body.get("currentPassword"));
    String next = str(body.get("newPassword"));
    if (current.isBlank() || next.length() < 8) throw new ApiException(400, "Valid current and new password required (min 8 chars).");
    Map<String, Object> user = db.one("SELECT password_hash FROM users WHERE id = ?", auth.userId);
    if (user == null) throw new ApiException(404, "User not found.");
    if (!BCrypt.checkpw(current, str(user.get("passwordHash")))) throw new ApiException(401, "Current password is incorrect.");
    db.update("UPDATE users SET password_hash = ?, password_setup_required=FALSE WHERE id = ?", BCrypt.hashpw(next, BCrypt.gensalt(12)), auth.userId);
    send(ex, 200, message("Password changed successfully."));
  }

  protected void profile(HttpExchange ex, Auth auth) throws IOException, SQLException {
    Map<String, Object> body = body(ex);
    String fullName = str(body.get("fullName"));
    if (fullName.isBlank()) throw new ApiException(400, "Full name is required.");
    try { db.update("ALTER TABLE users ALTER COLUMN avatar_url TYPE TEXT"); } catch (Exception ignored) {}
    if (body.containsKey("avatarUrl")) {
      db.update("UPDATE users SET full_name = ?, email = ?, avatar_url = ? WHERE id = ?", fullName, body.get("email"), blankNull(body.get("avatarUrl")), auth.userId);
    } else {
      db.update("UPDATE users SET full_name = ?, email = ? WHERE id = ?", fullName, body.get("email"), auth.userId);
    }
    send(ex, 200, message("Profile updated successfully."));
  }

  protected void mfaSetup(HttpExchange ex, Auth auth) throws IOException, SQLException {
    ensureMfa(); byte[] bytes=new byte[20]; new SecureRandom().nextBytes(bytes); String secret=base32(bytes);
    db.update("UPDATE users SET mfa_secret=?,mfa_enabled=FALSE WHERE id=?",secret,auth.userId);
    String account=auth.username==null?"user":auth.username; send(ex,200,Map.of("secret",secret,"otpauthUri","otpauth://totp/Noesis%20Manager:"+account+"?secret="+secret+"&issuer=Noesis%20Manager"));
  }
  protected void mfaEnable(HttpExchange ex, Auth auth) throws IOException, SQLException { ensureMfa();String code=str(body(ex).get("code"));Map<String,Object>u=db.one("SELECT mfa_secret FROM users WHERE id=?",auth.userId);if(u==null||!verifyTotp(str(u.get("mfaSecret")),code))throw new ApiException(400,"Invalid authentication code.");db.update("UPDATE users SET mfa_enabled=TRUE WHERE id=?",auth.userId);send(ex,200,message("Multi-factor authentication enabled.")); }
  protected void mfaDisable(HttpExchange ex, Auth auth) throws IOException, SQLException { ensureMfa();String password=str(body(ex).get("password"));Map<String,Object>u=db.one("SELECT password_hash FROM users WHERE id=?",auth.userId);if(u==null||!BCrypt.checkpw(password,str(u.get("passwordHash"))))throw new ApiException(401,"Password is incorrect.");db.update("UPDATE users SET mfa_enabled=FALSE,mfa_secret=NULL WHERE id=?",auth.userId);send(ex,200,message("Multi-factor authentication disabled.")); }
  private void ensureMfa(){try{db.update("ALTER TABLE users ADD COLUMN IF NOT EXISTS mfa_enabled BOOLEAN NOT NULL DEFAULT FALSE");}catch(Exception ignored){}try{db.update("ALTER TABLE users ADD COLUMN IF NOT EXISTS mfa_secret VARCHAR(64)");}catch(Exception ignored){}}
  private boolean verifyTotp(String secret,String code){try{if(secret.isBlank()||!code.matches("\\d{6}"))return false;byte[]key=base32Decode(secret);long step=System.currentTimeMillis()/30000L;for(long offset=-1;offset<=1;offset++){Mac mac=Mac.getInstance("HmacSHA1");mac.init(new SecretKeySpec(key,"HmacSHA1"));byte[]hash=mac.doFinal(ByteBuffer.allocate(8).putLong(step+offset).array());int pos=hash[hash.length-1]&15;int value=((hash[pos]&127)<<24)|((hash[pos+1]&255)<<16)|((hash[pos+2]&255)<<8)|(hash[pos+3]&255);if(String.format("%06d",value%1000000).equals(code))return true;}return false;}catch(Exception e){return false;}}
  private String base32(byte[] data){String alphabet="ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";StringBuilder out=new StringBuilder();int buffer=0,bits=0;for(byte b:data){buffer=(buffer<<8)|(b&255);bits+=8;while(bits>=5){out.append(alphabet.charAt((buffer>>(bits-5))&31));bits-=5;}}if(bits>0)out.append(alphabet.charAt((buffer<<(5-bits))&31));return out.toString();}
  private byte[] base32Decode(String value){String alphabet="ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();int buffer=0,bits=0;for(char c:value.toUpperCase().toCharArray()){int n=alphabet.indexOf(c);if(n<0)continue;buffer=(buffer<<5)|n;bits+=5;if(bits>=8){out.write((buffer>>(bits-8))&255);bits-=8;}}return out.toByteArray();}
  protected void forgot(HttpExchange ex) throws IOException {
    Map<String, Object> body = body(ex);
    if (str(body.get("email")).isBlank()) throw new ApiException(400, "Email is required.");
    send(ex, 200, message("If an account with that email exists, a password reset link has been sent."));
  }

}
