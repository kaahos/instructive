package instructive.recording;

import java.io.IOException;

/** The bytes read aren't a recording this reader understands, or the file is truncated. */
public final class RecordingFormatException extends IOException {
    public RecordingFormatException(String message) {
        super(message);
    }
}
