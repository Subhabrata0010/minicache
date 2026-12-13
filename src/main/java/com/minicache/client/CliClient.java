package com.minicache.client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Small interactive shell: type a command, see the reply. */
public class CliClient {

    public static void main(String[] args) throws IOException {
        String host = args.length > 0 ? args[0] : "localhost";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 6380;

        try (Socket socket = new Socket(host, port);
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8);
             BufferedReader console = new BufferedReader(new InputStreamReader(System.in))) {

            System.out.println("Connected to " + host + ":" + port + " (type QUIT to exit)");
            while (true) {
                System.out.print(host + ":" + port + "> ");
                String line = console.readLine();
                if (line == null) {
                    break;
                }
                if (line.isBlank()) {
                    continue;
                }
                out.println(line);
                String reply = in.readLine();
                if (reply == null) {
                    System.out.println("connection closed by server");
                    break;
                }
                printReply(reply, in);
                if (line.trim().equalsIgnoreCase("quit")) {
                    break;
                }
            }
        } catch (java.net.ConnectException e) {
            System.err.println("Could not connect to " + host + ":" + port + ", is the server running?");
        }
    }

    private static void printReply(String reply, BufferedReader in) throws IOException {
        if (reply.startsWith("*")) {
            int n = Integer.parseInt(reply.substring(1));
            if (n == 0) {
                System.out.println("(empty list)");
            }
            for (int i = 1; i <= n; i++) {
                System.out.println(i + ") " + format(in.readLine()));
            }
        } else {
            System.out.println(format(reply));
        }
    }

    private static String format(String reply) {
        if (reply == null || reply.isEmpty()) {
            return "";
        }
        String body = reply.substring(1);
        return switch (reply.charAt(0)) {
            case '+' -> body;
            case '-' -> "(error) " + body;
            case ':' -> "(integer) " + body;
            case '$' -> "\"" + body + "\"";
            case '_' -> "(nil)";
            default -> reply;
        };
    }
}
