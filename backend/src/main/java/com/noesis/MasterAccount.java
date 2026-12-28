package com.noesis;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import org.mindrot.jbcrypt.BCrypt;

/** Initial account provisioning for an empty installation. Existing accounts are never reset at startup. */
final class MasterAccount {
    static void bootstrap(BackendSupport.Env env) throws Exception {
        try (Connection db = DriverManager.getConnection(env.jdbcUrl(), env.dbUser(), env.dbPassword())) {
            db.setAutoCommit(false);
            try (var stmt = db.createStatement()) {
                stmt.execute("LOCK TABLE users IN SHARE ROW EXCLUSIVE MODE");
                try (var rows = stmt.executeQuery("SELECT EXISTS (SELECT 1 FROM users)")) {
                    rows.next();
                    if (rows.getBoolean(1)) { db.commit(); return; }
                }
                String password = env.value("NOESIS_MASTER_PASSWORD", "");
                if (password.isBlank()) throw new IllegalStateException("Set NOESIS_MASTER_PASSWORD for initial account provisioning.");
                try (PreparedStatement insert = db.prepareStatement("""
                    INSERT INTO users (username,email,password_hash,full_name,role,platform_access)
                    VALUES ('shivanshu_dev','shivanshu_dev@localhost.invalid',?,'Shivanshu','admin',
                        ARRAY['test-automation','csd-studio','tenant-provisioning'])
                    """)) {
                    insert.setString(1, BCrypt.hashpw(password, BCrypt.gensalt(12)));
                    insert.executeUpdate();
                }
                db.commit();
            } catch (Exception e) { db.rollback(); throw e; }
        }
    }
}
