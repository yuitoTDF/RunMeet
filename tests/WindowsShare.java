import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.media.audio.AudioDeviceModule;
import dev.onvoid.webrtc.media.audio.AudioLayer;
import dev.onvoid.webrtc.media.video.VideoTrackSink;
import dev.runmeet.Screen;
import org.json.JSONArray;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

// Local Windows desktop only, no signaling or network. Run from repository root:
// java -cp "clients/windows/build/bundle/*" tests/WindowsShare.java
class WindowsShare {
    record Size(int width, int height) {}

    static Size await(LinkedBlockingQueue<Size> frames, Size expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        Size size;
        while ((size = frames.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) != null) {
            if (expected == null || size.equals(expected)) return size;
        }
        throw new AssertionError("No screen frame matching " + expected);
    }

    public static void main(String[] args) {
        try {
            checkCapture();
            System.exit(0);
        } catch (Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }

    static void checkCapture() throws Exception {
        var factory = new PeerConnectionFactory(new AudioDeviceModule(AudioLayer.kDummyAudio));
        var screen = new Screen(factory);
        var display = screen.sources(false).get(0);
        var output = screen.add("viewer");
        var frames = new LinkedBlockingQueue<Size>();
        VideoTrackSink sink = frame -> {
            try { frames.add(new Size(frame.buffer.getWidth(), frame.buffer.getHeight())); }
            finally { frame.release(); }
        };
        output.getTrack().addSink(sink);
        try {
            screen.start(display.id, false, "display", 0);
            var full = await(frames, null);
            output.select(new JSONArray("[0.5,0.5,0.5,0.5]"));
            var roi = await(frames, new Size((full.width / 2) & ~1, (full.height / 2) & ~1));
            frames.clear();
            screen.start(display.id, false, "restart", 0);
            await(frames, full);
            screen.stop();
            screen.stop();
            if (screen.getActive()) throw new AssertionError("Still capturing");
            System.out.println("Restart + ROI: " + full + " -> " + roi + " -> " + full);
        } finally {
            screen.stop();
            output.getTrack().removeSink(sink);
            screen.remove("viewer");
        }
    }
}
