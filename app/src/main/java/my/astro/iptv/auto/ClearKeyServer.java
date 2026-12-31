package my.astro.iptv.auto;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Tiny localhost HTTP server that answers every request with a fixed
 * ClearKey license JSON body. Media3's HttpMediaDrmCallback POSTs its
 * license request here and gets {"keys":[...]} back.
 */
final class ClearKeyServer {

    final int port;
    private final ServerSocket serverSocket;
    private final byte[] responseBody;
    private Thread thread;
    private volatile boolean running;

    ClearKeyServer(String json) throws IOException {
        this.responseBody = json.getBytes(StandardCharsets.UTF_8);
        this.serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        this.port = serverSocket.getLocalPort();
    }

    void start() {
        running = true;
        thread = new Thread(this::serve, "ClearKeyServer");
        thread.setDaemon(true);
        thread.start();
    }

    private void serve() {
        while (running) {
            try (Socket s = serverSocket.accept()) {
                s.setSoTimeout(5000);
                BufferedReader br = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                // read request head (up to blank line); ignore body
                String line;
                while ((line = br.readLine()) != null && !line.isEmpty()) {
                    // consume
                }
                OutputStream os = s.getOutputStream();
                byte[] head = ("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + responseBody.length + "\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
                os.write(head);
                os.write(responseBody);
                os.flush();
            } catch (IOException e) {
                if (running) {
                    try { Thread.sleep(50); } catch (InterruptedException ie) { break; }
                }
            }
        }
    }

    void stop() {
        running = false;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
    }
}
