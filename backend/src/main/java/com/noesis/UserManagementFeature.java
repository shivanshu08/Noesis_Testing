package com.noesis;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.mindrot.jbcrypt.BCrypt;

class UserManagementFeature extends AuthFeature {
  protected void users(HttpExchange ex, Auth auth) throws IOException, SQLException {
    admin(auth); ensureAssignments(); ensureUserLockout(); ensurePlatformAccess();
    send(ex, 200, db.rows("""
        SELECT u.id, u.username, u.email, u.full_name, u.role, u.is_active, u.avatar_url, u.last_login,
          u.run_count, u.suites_created, u.scripts_registered, u.created_at,
          u.failed_login_attempts, u.is_locked, u.locked_at, u.unlocked_at,
          %s AS platform_access,
          COALESCE(sa_counts.assigned_script_count, 0)::int AS assigned_script_count
        FROM users u
        LEFT JOIN (SELECT user_id, COUNT(*)::int AS assigned_script_count FROM script_assignments GROUP BY user_id) sa_counts ON sa_counts.user_id = u.id
        ORDER BY u.created_at DESC
        """.formatted(EFFECTIVE_PLATFORM_ACCESS)));
  }

  protected void createUser(HttpExchange ex, Auth auth) throws IOException, SQLException {
    admin(auth); ensurePlatformAccess(); Map<String, Object> body = body(ex);
    String username = str(body.get("username")), password = str(body.get("password")), fullName = str(body.get("fullName"));
    if (username.isBlank() || password.isBlank() || fullName.isBlank()) throw new ApiException(400, "Username, password, and full name are required.");
    Map<String, Object> created = db.one("INSERT INTO users (username, email, password_hash, full_name, role, is_active, avatar_url, platform_access) VALUES (?, ?, ?, ?, ?::user_role, ?, ?, ?::text[]) RETURNING id",
        username, body.get("email"), BCrypt.hashpw(password, BCrypt.gensalt(12)), fullName, body.getOrDefault("role", "tester"), body.getOrDefault("isActive", true), body.get("avatarUrl"), textArray(body.getOrDefault("platformAccess", List.of("test-automation"))));
    send(ex, 201, Map.of("message", "User created successfully.", "userId", created.get("id")));
  }

  protected void updateUser(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); ensurePlatformAccess(); Map<String, Object> body = body(ex);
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
        }
        connection.commit();
      } catch (SQLException | RuntimeException e) {
        connection.rollback();
        throw e;
      }
    }
    send(ex, 200, message("User updated successfully."));
  }

  protected void lockUser(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); boolean locked = Boolean.TRUE.equals(body(ex).get("isLocked"));
    if (locked && id == auth.userId) throw new ApiException(400, "You cannot lock your own account.");
    int rows = locked ? db.update("UPDATE users SET is_locked = TRUE, failed_login_attempts = 3, locked_at = NOW(), locked_by = ? WHERE id = ?", auth.userId, id)
        : db.update("UPDATE users SET is_locked = FALSE, failed_login_attempts = 0, unlocked_at = NOW(), unlocked_by = ? WHERE id = ?", auth.userId, id);
    if (rows == 0) throw new ApiException(404, "User not found.");
    send(ex, 200, message("User " + (locked ? "locked" : "unlocked") + " successfully."));
  }

  protected void deleteUser(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    admin(auth); if (id == auth.userId) throw new ApiException(400, "You cannot delete your own account.");
    db.update("DELETE FROM users WHERE id = ?", id); send(ex, 204, null);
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
