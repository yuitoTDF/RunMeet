import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.media.audio.AudioDeviceModule;
import dev.onvoid.webrtc.media.audio.AudioLayer;
import dev.onvoid.webrtc.media.video.desktop.ScreenCapturer;
import dev.onvoid.webrtc.media.video.desktop.WindowCapturer;
import dev.runmeet.Meeting;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

class NativeMeeting {
    static Meeting client() {
        return new Meeting(() -> new PeerConnectionFactory(new AudioDeviceModule(AudioLayer.kDummyAudio)));
    }

    public static void main(String[] args) {
        try {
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
                a.join(invite, "Alice");
                b.join(invite.substring(invite.indexOf("runmeet://")), "Bob");
                new Timer(250, new ActionListener() {
                    boolean sentLeave;

                    @Override public void actionPerformed(ActionEvent e) {
                        try {
                            checkMeeting();
                        } catch (Throwable failure) {
                            done.completeExceptionally(failure);
                        }
                        if (done.isDone()) ((Timer)e.getSource()).stop();
                    }

                    void checkMeeting() {
                        if (sentLeave) {
                            if (!b.getTitle().equals("Native") || !b.getStatus().isEmpty()) {
                                throw new AssertionError("Remaining client disconnected or failed: " + b.getStatus());
                            }
                            if (b.getPeers().isEmpty()) {
                                b.leave("");
                                done.complete(null);
                            }
                        } else if (!a.getPeers().isEmpty() && !b.getPeers().isEmpty()) {
                            if (a.getMessages().contains("Bob：pong") && b.getMessages().contains("Alice：ping")) {
                                System.out.println("Native bidirectional data channel OK");
                                a.leave("");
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
