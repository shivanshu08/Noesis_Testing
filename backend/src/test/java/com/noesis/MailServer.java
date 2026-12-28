package com.noesis;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Accepts mail on a local port and keeps it, so that tests can see who would have received what. */
final class MailServer {
  record Mail(List<String> recipients, String content) {}

  final Queue<Mail> received = new ConcurrentLinkedQueue<>();
  private final ServerSocket server;

  MailServer() throws IOException {
    server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
    var thread = new Thread(this::accept, "test-mail-server");
    thread.setDaemon(true);
    thread.start();
  }

  int port() { return server.getLocalPort(); }

  private void accept() {
    while (true) {
      try (var client = server.accept()) { serve(client); }
      catch (IOException e) { System.err.println("Test mail server: " + e.getMessage()); }
    }
  }

  private void serve(Socket client) throws IOException {
    var in = new java.io.BufferedReader(new java.io.InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
    var out = client.getOutputStream();
    var recipients = new ArrayList<String>();
    out.write("220 test\r\n".getBytes());
    for (String line; (line = in.readLine()) != null;) {
      String reply = "250 OK";
      if (line.startsWith("RCPT TO:")) recipients.add(line.substring(8).trim());
      else if (line.equals("QUIT")) reply = "221 Bye";
      else if (line.equals("DATA")) {
        out.write("354 Send\r\n".getBytes());
        var content = new StringBuilder();
        while (!(line = in.readLine()).equals(".")) content.append(line).append('\n');
        received.add(new Mail(List.copyOf(recipients), content.toString()));
      }
      out.write((reply + "\r\n").getBytes());
    }
  }
}
