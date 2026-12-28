package com.noesis;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
public class NoesisTestingApplication extends ApiRouter {
  private HttpServer server;

  public static void main(String[] args) throws Exception {
    Env.loadDotenv();
    NoesisTestingApplication app = new NoesisTestingApplication();
    app.start();
  }

  void start() throws Exception {
    ensureSchema();
    ensureGatewaySchema();
    MasterAccount.bootstrap(env);
    db.update("ALTER TABLE scheduled_runs ADD COLUMN IF NOT EXISTS playwright_options JSONB");
    db.update("ALTER TABLE execution_results ADD COLUMN IF NOT EXISTS blocked_by_script_id INT REFERENCES scripts(id) ON DELETE SET NULL");
    db.update("ALTER TABLE execution_results ADD COLUMN IF NOT EXISTS failure_details JSONB");
    db.update("ALTER TABLE execution_results ADD COLUMN IF NOT EXISTS yaml_hash TEXT");
    ensureExecutionStorage();
    int port = env.intValue("PORT", 3000);
    server = HttpServer.create(new InetSocketAddress(port), 0);
    server.createContext("/", this::handle);
    server.setExecutor(Executors.newCachedThreadPool());
    recoverInterruptedPlaywrightRuns();
    Runtime.getRuntime().addShutdownHook(new Thread(this::stop));
    server.start();
    initScheduler();
    executionExecutor.execute(this::storeExistingReports);
    System.out.println("Noesis plain Java API running on port " + port);
  }

  void stop() {
    shutdownScheduler();
    activeProcesses.values().forEach(process -> terminateProcessTree(process, 1000));
    browserProcesses.forEach(process -> terminateProcessTree(process, 1000));
    server.stop(0);
  }
}
