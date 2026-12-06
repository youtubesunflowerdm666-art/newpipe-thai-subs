package org.schabi.newpipe.player.subtitle;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.TransferListener;

import java.io.IOException;

/**
 * Serves a translated Thai caption track that was produced by {@link ThaiSubtitleService}.
 *
 * <p>ExoPlayer needs a {@link Uri} for every subtitle source, so the translated TTML is exposed
 * through a private {@code newpipe-thai://} URI and resolved from the service instead of the
 * network. Opening blocks until the translation is ready, which keeps playback untouched: the
 * subtitle load happens on ExoPlayer's loader thread and a failure ends the text stream only.</p>
 */
public final class ThaiSubtitleDataSource implements DataSource {
    @Nullable
    private Uri uri;
    @Nullable
    private byte[] data;
    private int position;

    public static final class Factory implements DataSource.Factory {
        @NonNull
        @Override
        public DataSource createDataSource() {
            return new ThaiSubtitleDataSource();
        }
    }

    @Override
    public void addTransferListener(@NonNull final TransferListener transferListener) {
        // Everything is served from memory, there is nothing to report to a listener.
    }

    @Override
    public long open(@NonNull final DataSpec dataSpec) throws IOException {
        final String key = dataSpec.uri.getLastPathSegment();
        if (key == null || key.isEmpty()) {
            throw new IOException("Thai subtitle URI without a key");
        }
        uri = dataSpec.uri;
        data = ThaiSubtitleService.await(key);
        position = 0;
        return data.length;
    }

    @Override
    public int read(@NonNull final byte[] buffer, final int offset, final int length) {
        if (data == null || position >= data.length) {
            return C.RESULT_END_OF_INPUT;
        }
        final int count = Math.min(length, data.length - position);
        System.arraycopy(data, position, buffer, offset, count);
        position += count;
        return count;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return uri;
    }

    @Override
    public void close() {
        data = null;
        position = 0;
    }
}
