package com.noesis;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

class NotificationFeature extends ExecutionFeature {
  protected void notifications(HttpExchange ex, Auth auth, Map<String, String> q) throws IOException, SQLException {
    int days = Integer.parseInt(q.getOrDefault("days", "30"));
    send(ex, 200, db.rows("SELECT * FROM notifications WHERE (user_id = ? OR user_id IS NULL) AND created_at >= NOW() - (? || ' days')::interval ORDER BY created_at DESC LIMIT 200", auth.userId, days));
  }

  protected void createNotification(HttpExchange ex, Auth auth) throws IOException, SQLException {
    Map<String, Object> b = body(ex);
    int targetUser = intValue(b.get("user_id"), auth.userId);
    if (targetUser != auth.userId) admin(auth);
    send(ex, 200, db.one("INSERT INTO notifications (user_id, severity, summary, detail, icon, source, category, action_url) VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id, created_at",
        targetUser, b.get("severity"), b.get("summary"), b.get("detail"), b.get("icon"), b.getOrDefault("source", "System"), b.getOrDefault("category", "General"), b.get("action_url")));
  }

  /** People manage their own notifications. Only administrators can remove one that was sent to everyone. */
  private static final String OWN_NOTIFICATION = "(user_id = ? OR (user_id IS NULL AND ?))";

  protected void readNotification(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    int updated = db.update("UPDATE notifications SET is_read = TRUE WHERE id = ? AND " + OWN_NOTIFICATION, id, auth.userId, true);
    send(ex, 200, Map.of("success", true, "updated", updated));
  }
  protected void deleteNotification(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    int deleted = db.update("DELETE FROM notifications WHERE id = ? AND " + OWN_NOTIFICATION, id, auth.userId, "admin".equals(auth.role));
    send(ex, 200, Map.of("success", true, "deleted", deleted));
  }
  protected void readNotifications(HttpExchange ex, Auth auth) throws IOException, SQLException { db.update("UPDATE notifications SET is_read = TRUE WHERE user_id = ? OR user_id IS NULL", auth.userId); send(ex, 200, Map.of("success", true)); }
  protected void clearNotifications(HttpExchange ex, Auth auth) throws IOException, SQLException {
    int deleted = db.update("DELETE FROM notifications WHERE " + OWN_NOTIFICATION, auth.userId, "admin".equals(auth.role));
    send(ex, 200, Map.of("success", true, "deleted", deleted));
  }
  protected void markNotifications(HttpExchange ex, Auth auth) throws IOException, SQLException { updateNotificationIds(ex, auth, true, "UPDATE notifications SET is_read = TRUE", "updated"); }
  protected void deleteNotifications(HttpExchange ex, Auth auth) throws IOException, SQLException { updateNotificationIds(ex, auth, "admin".equals(auth.role), "DELETE FROM notifications", "deleted"); }

  private void updateNotificationIds(HttpExchange ex, Auth auth, boolean includeShared, String action, String countKey) throws IOException, SQLException {
    List<Integer> ids = intList(body(ex).get("ids"));
    if (ids.isEmpty()) throw new ApiException(400, "Invalid IDs");
    var params = prepend(auth.userId, prepend(includeShared, ids));
    int changed = db.update(action + " WHERE " + OWN_NOTIFICATION + " AND id IN (" + placeholders(ids.size()) + ")", params.toArray());
    send(ex, 200, Map.of("success", true, countKey, changed));
  }

}
