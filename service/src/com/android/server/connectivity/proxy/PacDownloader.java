/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.connectivity.proxy;

import android.annotation.Hide;
import android.net.Network;
import android.net.Uri;
import android.net.commercial.PacKey;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.android.internal.annotations.VisibleForTesting;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.function.BiConsumer;

/**
 * This class is responsible for downloading PAC scripts.
 */
@Hide
public class PacDownloader {
    private static final String TAG = "PacDownloader";

    private final Dependencies mDeps;

    private final Handler mHandler;

    private static final long MAX_PAC_SIZE = 20 * 1000 * 1000;

    public PacDownloader() {
        this(new Dependencies());
    }

    public static class Dependencies {
        @VisibleForTesting
        URLConnection openConnection(URL url, Network network) throws IOException {
            return network != null ? network.openConnection(url, java.net.Proxy.NO_PROXY)
                    : url.openConnection(java.net.Proxy.NO_PROXY);
        }

        @VisibleForTesting
        Handler createDefaultHandler() {
            final HandlerThread thread = new HandlerThread("PacDownloaderThread");
            thread.start();
            return new Handler(thread.getLooper());
        }
    }

    @VisibleForTesting
    PacDownloader(Dependencies deps) {
        mDeps = deps;
        mHandler = mDeps.createDefaultHandler();
    }

    private String downloadFile(Uri uri, Network network) throws IOException {
        URL url = new URL(uri.toString());
        URLConnection connection = mDeps.openConnection(url, network);
        // Explicitly disable HTTP cache, since generally we need to refetch the PAC script from
        // the server as its content may have changed.
        connection.setUseCaches(false);
        // TODO (b/512358110): Setting connection timeout and read timeout to 10 and 20 seconds
        // respective for now. This is necessary so that slow downloads don't block the thread for
        // too long. We likely need to reconsider this in the future, see the related bug for more
        // information.
        connection.setConnectTimeout(10 * 1000);
        connection.setReadTimeout(20 * 1000);

        // TODO (b/509865860): Handle different HTTP error codes.
        long contentLength = connection.getContentLengthLong();
        if (contentLength > MAX_PAC_SIZE) {
            throw new IOException("PAC file is too big: " + contentLength + " bytes");
        }

        ByteArrayOutputStream bytes = new ByteArrayOutputStream(
                contentLength > 0 ? (int) contentLength : 1024);

        try (InputStream inputStream = connection.getInputStream()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = inputStream.read(buffer)) != -1) {
                bytes.write(buffer, 0, count);
                if (bytes.size() > MAX_PAC_SIZE) {
                    throw new IOException(
                            "PAC file is too big: at least " + bytes.size() + " bytes");
                }
            }
        }

        // TODO (b/509816413): Figure out the correct character set to use. For example, we can look
        //  at the "Content-Type" header. See the attached bug for more information.
        return bytes.toString("UTF-8");
    }

    /**
     * Downloads PAC script from the given url on the default network of the system server. When the
     * PAC script is successfully downloaded, the callback is invoked passing the downloaded file.
     * On error, an error message is logged and the download is rescheduled.
     */
    public void downloadPacScript(PacKey pacKey, BiConsumer<PacKey, String> callback) {
        // Right now all downloads are happening on a single thread. One consequence of this is that
        // a slow download can stall other downloads (although we somewhat combat that with explicit
        // download timeouts). This is deemed acceptable, since there shouldn't be many PAC scripts
        // running on the system (2-3 PAC scripts should cover most of the use cases).
        //
        // TODO: Migrate to HttpEngine in the future to enable asynchronous and concurrent
        // downloads.
        mHandler.post(
                () -> {
                    String script;
                    try {
                        script = downloadFile(pacKey.pacUrl, pacKey.network);
                    } catch (IOException e) {
                        script = null;
                        Log.w(TAG, "Failed to load PAC file: " + pacKey.pacUrl + ": " + e);
                    }

                    callback.accept(pacKey, script);
                });
    }
}
