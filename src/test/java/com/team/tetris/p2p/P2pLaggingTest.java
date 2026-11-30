package com.team.tetris.p2p;

import com.team.tetris.common.Difficulty;
import com.team.tetris.game.item.ItemRegistry;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class P2pLaggingTest {
    @Test
    void delayedPingResponseIsReportedAsLagging() throws Exception {
        int port = availablePort();
        P2pSession session = new P2pSession(ItemRegistry.defaults(), () -> Difficulty.NORMAL, () -> { }, port);
        CountDownLatch pongSent = new CountDownLatch(1);
        AtomicReference<IOException> peerFailure = new AtomicReference<>();

        try {
            onEdt(session::host);
            waitFor(() -> session.status().contains("상대 접속 대기 중") || session.hasError());
            assertFalse(session.hasError(), session.status());

            Thread.startVirtualThread(() -> {
                boolean replied = false;
                try (Socket peer = new Socket(InetAddress.getLoopbackAddress(), port);
                     DataOutputStream out = new DataOutputStream(peer.getOutputStream());
                     DataInputStream in = new DataInputStream(peer.getInputStream())) {
                    out.writeInt(P2pProtocol.SIGNATURE);
                    out.writeShort(P2pProtocol.VERSION);
                    out.flush();
                    if (in.readInt() != P2pProtocol.SIGNATURE || in.readUnsignedShort() != P2pProtocol.VERSION) {
                        throw new IOException("Unexpected P2P handshake");
                    }

                    while (true) {
                        P2pProtocol.Message message = P2pProtocol.read(in);
                        if (message instanceof P2pProtocol.Ping ping) {
                            Thread.sleep(750);
                            P2pProtocol.write(out, new P2pProtocol.Pong(ping.token()));
                            replied = true;
                            pongSent.countDown();
                        }
                    }
                } catch (EOFException disconnected) {
                    if (!replied) peerFailure.set(disconnected);
                } catch (IOException failure) {
                    if (!replied) peerFailure.set(failure);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    peerFailure.set(new IOException("Peer simulator was interrupted", interrupted));
                }
            });

            waitFor(() -> session.state() == P2pSession.State.LOBBY || session.hasError());
            assertFalse(session.hasError(), session.status());
            assertTrue(pongSent.await(5, TimeUnit.SECONDS), "Peer did not receive and answer a ping");
            waitFor(() -> session.roundTripMillis() >= 500);
            assertTrue(session.lagging(), "A delayed round trip should be reported as lag");
            assertNull(peerFailure.get(), () -> "Peer simulator failed: " + peerFailure.get());
        } finally {
            onEdt(session::close);
        }
    }

    private static int availablePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void waitFor(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            AtomicBoolean satisfied = new AtomicBoolean();
            onEdt(() -> satisfied.set(condition.getAsBoolean()));
            if (satisfied.get()) return;
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for the P2P session");
    }

    private static void onEdt(Runnable action) throws Exception {
        try {
            SwingUtilities.invokeAndWait(action);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof AssertionError assertion) throw assertion;
            if (failure.getCause() instanceof Exception exception) throw exception;
            throw failure;
        }
    }
}
