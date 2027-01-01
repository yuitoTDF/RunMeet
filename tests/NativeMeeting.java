import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.media.audio.AudioDeviceModule;
import dev.onvoid.webrtc.media.audio.AudioLayer;
import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrackSink;
import dev.onvoid.webrtc.media.video.desktop.ScreenCapturer;
import dev.onvoid.webrtc.media.video.desktop.WindowCapturer;
import dev.runmeet.Meeting;
import dev.runmeet.ChatMessage;
import dev.runmeet.Screen;
import dev.runmeet.Viewport;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

class NativeMeeting {
    static void testGestures() {
        var full = new Viewport();
        var zoom = full.move(.3f, .6f, .1f, -.1f, 2f);
        // The pixel under the old centroid should follow the moving fingers.
        if (Math.abs(zoom.getLeft() + .4f / zoom.getScale() - .3f) > .00001f ||
            Math.abs(zoom.getTop() + .5f / zoom.getScale() - .6f) > .00001f)
            throw new AssertionError("Pinch lost focus");
        var edge = zoom.move(.5f, .5f, -10f, 10f, 10f);
        if (!edge.equals(new Viewport(.875f, 0f, 8f))) throw new AssertionError("Pan bounds");
        if (!edge.move(.4f, .5f, 0f, 0f, .1f).equals(full) || !full.request().isNull("roi"))
            throw new AssertionError("Pinch to restore");
    }

    // Substitute synthetic capture only; exercise the real data channel, crop, encoder and decoder.
    static class ShareCheck {
        final Viewport full = new Viewport();
        final Viewport center = full.move(.5f, .5f, 0f, 0f, 2f);
        volatile int decodedWidth, decodedHeight;
        final VideoTrackSink sink = frame -> {
            try {
                decodedWidth = frame.buffer.getWidth();
                decodedHeight = frame.buffer.getHeight();
            } finally { frame.release(); }
        };
        int step, tick;
        static Object field(Object target, String name) throws Exception {
            var f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        }
        boolean advance(Meeting sender, Meeting viewer) throws Exception {
            var screen = sender.getShare();
            var rx = viewer.getPeers().values().iterator().next();
            var active = Screen.class.getDeclaredMethod("setActive", boolean.class);
            active.setAccessible(true);
            if (!screen.getActive()) {
                screen.add("other-viewer");
                active.invoke(screen, true);
                sender.update();
                return false;
            }
            if (!rx.getCanCrop() || !rx.getSharing()) return false;
            if (tick == 0) rx.getVisible().addSink(sink);
            var capture = (VideoTrackSink) field(screen, "sink");
            var output = field(sender.getPeers().values().iterator().next(), "output");
            var buf = NativeI420Buffer.allocate(640, 480);
            buf.getDataY().put(new byte[640 * 480]);
            buf.getDataU().put(new byte[320 * 240]);
            buf.getDataV().put(new byte[320 * 240]);
            buf.getDataY().put(0, (byte) ++tick);
            var duplicate = buf.copy();
            capture.onVideoFrame(new VideoFrame(buf, System.nanoTime()));
            var last = field(output, "last");
            capture.onVideoFrame(new VideoFrame(duplicate, System.nanoTime()));
            if (!last.equals(field(output, "last"))) throw new AssertionError("Duplicate frame sent");
            if (step == 0 && decodedWidth == 640 && decodedHeight == 480) {
                rx.requestZoom(center.request());
                step++;
            } else if (step == 1 && decodedWidth == 320 && decodedHeight == 240) {
                var viewers = (java.util.Map<?, ?>) field(screen, "viewers");
                if (field(viewers.get("other-viewer"), "crop") != null) throw new AssertionError("Shared zoom state");
                rx.requestZoom(full.request());
                step++;
            } else if (step == 2 && decodedWidth == 640 && decodedHeight == 480) {
                rx.getVisible().removeSink(sink);
                screen.remove("other-viewer");
                active.invoke(screen, false);
                System.out.println("Native share 640x480 -> 320x240 -> 640x480, independent views and static suppression OK");
                return true;
            }
            return false;
        }
    }

    static Meeting client() {
        return new Meeting(() -> new PeerConnectionFactory(new AudioDeviceModule(AudioLayer.kDummyAudio)));
    }

    public static void main(String[] args) {
        try {
            testGestures();
            String invite = new BufferedReader(new InputStreamReader(System.in)).readLine();
            if (System.getProperty("os.name").startsWith("Windows")) {
                Class.forName("dev.onvoid.webrtc.PeerConnectionFactory");
                var display = new ScreenCapturer();
                try { System.out.println("Displays: " + display.getDesktopSources().size()); }
                finally { display.dispose(); }
                var window = new WindowCapturer();
                try { System.out.println("Windows: " + window.getDesktopSources().size()); }
                finally { window.dispose(); }
            }
            Meeting a = client(), b = client();
            var done = new CompletableFuture<Void>();
            SwingUtilities.invokeAndWait(() -> {
                a.toggleMic();
                a.join(invite, "Alice");
                a.toggleHand(); // No peer yet: the initial channel state must include the hand.
                b.join(invite.substring(invite.indexOf("runmeet://")), "Bob：设计");
                new Timer(100, new ActionListener() {
                    boolean sentLeave;
                    int handStep;
                    final ShareCheck share = new ShareCheck();

                    @Override public void actionPerformed(ActionEvent e) {
                        try {
                            checkMeeting();
                        } catch (Throwable failure) {
                            done.completeExceptionally(failure);
                        }
                        if (done.isDone()) ((Timer)e.getSource()).stop();
                    }

                    void checkMeeting() throws Exception {
                        if (sentLeave) {
                            if (!b.getTitle().equals("Native") || !b.getStatus().isEmpty()) {
                                throw new AssertionError("Remaining client disconnected or failed: " + b.getStatus());
                            }
                            if (b.getPeers().isEmpty()) {
                                b.leave("");
                                done.complete(null);
                            }
                        } else if (!a.getPeers().isEmpty() && !b.getPeers().isEmpty()) {
                            // DataChannel callbacks run on this same EDT. Yield after each change.
                            var alice = b.getPeers().values().iterator().next();
                            var bob = a.getPeers().values().iterator().next();
                            if (handStep == 0) {
                                if (!alice.getHandRaised()) return;
                                a.toggleHand();
                                b.toggleHand();
                                handStep++;
                                return;
                            }
                            if (handStep == 1) {
                                if (alice.getHandRaised() || !bob.getHandRaised()) return;
                                b.toggleHand();
                                handStep++;
                                return;
                            }
                            if (handStep == 2) {
                                if (bob.getHandRaised()) return;
                                handStep++;
                                System.out.println("Native initial and bidirectional raised-hand sync OK");
                            }
                            if (a.getMessages().contains(new ChatMessage("Bob：设计", "pong")) &&
                                    b.getMessages().contains(new ChatMessage("Alice", "ping"))) {
                                if (!b.getPeers().values().iterator().next().getMicrophone()) return;
                                if (a.getConnecting() || b.getConnecting()) throw new AssertionError("Still connecting");
                                if (!share.advance(a, b)) return;
                                System.out.println("Native bidirectional data channel OK");
                                a.toggleHand();
                                a.leave("");
                                if (a.getHandRaised()) throw new AssertionError("Hand persisted after leaving");
                                sentLeave = true;
                            } else {
                                a.chat("ping");
                                b.chat("pong");
                            }
                        }
                    }
                }).start();
            });
            done.get(30, TimeUnit.SECONDS);
            System.out.println("Native peer departure OK");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }
}
