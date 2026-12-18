package com.neon.tvcast;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class Discovery {
    private static final String REQUEST = "TVCAST-DISCOVER/1 ";
    private static final String REPLY = "TVCAST/1 ";

    static void respond(DatagramSocket socket, String deviceName) throws IOException {
        String name = deviceName.replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.length() > 40) name = name.substring(0, 40);
        if (name.isEmpty()) name = "Экран по сети";
        byte[] buffer = new byte[192];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        while (!socket.isClosed()) {
            packet.setLength(buffer.length);
            socket.receive(packet);
            if (!lanAddress(packet.getAddress()) || packet.getLength() != REQUEST.length() + 16) continue;
            String raw = new String(buffer, 0, packet.getLength(), StandardCharsets.US_ASCII);
            if (!raw.startsWith(REQUEST)) continue;
            String nonce = raw.substring(REQUEST.length());
            if (!nonce.matches("[0-9a-f]{16}")) continue;
            byte[] answer = (REPLY + nonce + " " + name).getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(answer, answer.length, packet.getSocketAddress()));
        }
    }

    static Map<String, String> find() throws IOException {
        Map<String, String> devices = new LinkedHashMap<>();
        String nonce = String.format(Locale.US, "%016x", new SecureRandom().nextLong());
        byte[] query = (REQUEST + nonce).getBytes(StandardCharsets.US_ASCII);
        String expected = REPLY + nonce + " ";
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            Enumeration<NetworkInterface> adapters = NetworkInterface.getNetworkInterfaces();
            while (adapters != null && adapters.hasMoreElements()) {
                NetworkInterface adapter = adapters.nextElement();
                if (!adapter.isUp() || adapter.isLoopback()) continue;
                for (InterfaceAddress address : adapter.getInterfaceAddresses()) {
                    if (lanAddress(address.getAddress()) && address.getBroadcast() != null) {
                        broadcast(socket, query, address.getBroadcast());
                    }
                }
            }
            broadcast(socket, query, InetAddress.getByName("255.255.255.255"));
            long deadline = System.nanoTime() + 1600000000L;
            byte[] data = new byte[192];
            DatagramPacket packet = new DatagramPacket(data, data.length);
            while (System.nanoTime() < deadline) {
                socket.setSoTimeout((int) Math.max(1, (deadline - System.nanoTime()) / 1000000));
                try {
                    packet.setLength(data.length);
                    socket.receive(packet);
                } catch (SocketTimeoutException finished) {
                    break;
                }
                if (!lanAddress(packet.getAddress()) || packet.getPort() != Wire.PORT) continue;
                String raw = new String(data, 0, packet.getLength(), StandardCharsets.UTF_8);
                if (!raw.startsWith(expected)) continue;
                String name = raw.substring(expected.length()).trim();
                if (!name.isEmpty()) devices.put(packet.getAddress().getHostAddress(), name);
            }
        }
        return devices;
    }

    private static boolean lanAddress(InetAddress address) {
        return address instanceof Inet4Address && address.isSiteLocalAddress();
    }

    private static void broadcast(DatagramSocket socket, byte[] payload, InetAddress target) {
        try {
            socket.send(new DatagramPacket(payload, payload.length, target, Wire.PORT));
        } catch (IOException ignored) {
        }
    }
}
