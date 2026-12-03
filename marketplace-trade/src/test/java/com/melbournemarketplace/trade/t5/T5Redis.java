package com.melbournemarketplace.trade.t5;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

// Minimal RESP2 client for the experiment; avoids adding another Redis client to test scope.
final class T5Redis implements AutoCloseable {
    final Socket socket;
    final InputStream input;
    final OutputStream output;
    T5Redis(String host, int port) throws IOException {
        socket = new Socket(host, port);
        socket.setSoTimeout(3000);
        input = socket.getInputStream(); output = socket.getOutputStream();
    }
    synchronized Object call(String... args) throws IOException {
        output.write(("*" + args.length + "\r\n").getBytes(StandardCharsets.UTF_8));
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            output.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.UTF_8));
            output.write(bytes); output.write('\r'); output.write('\n');
        }
        output.flush();
        return reply();
    }
    Object reply() throws IOException {
        int prefix = input.read(); String line = line();
        return switch (prefix) {
            case '+' -> line;
            case ':' -> Long.parseLong(line);
            case '$' -> {
                int size = Integer.parseInt(line);
                if (size == -1) yield null;
                String value = new String(input.readNBytes(size), StandardCharsets.UTF_8);
                input.readNBytes(2); yield value;
            }
            case '*' -> {
                var items = new java.util.ArrayList<Object>();
                for (int i = Integer.parseInt(line); i > 0; i--) items.add(reply());
                yield items;
            }
            default -> throw new IOException("Redis: " + line);
        };
    }
    String line() throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int value; (value = input.read()) != '\r';) {
            if (value == -1) throw new EOFException();
            bytes.write(value);
        }
        input.read(); return bytes.toString(StandardCharsets.UTF_8);
    }
    public void close() throws IOException {socket.close();}
}
