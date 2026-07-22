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

package android.net.commercial;

import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.net.Network;
import android.net.Uri;
import android.util.Log;

import com.android.internal.annotations.VisibleForTesting;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.Proxy;
import java.net.Proxy.Type;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;

/**
 * A {@link ProxySelector} that uses a PAC script corresponding to a certain PAC key
 * (PAC URL + optional network) to resolve URLs.
 */
@Hide
public class ContextualPacProxySelector extends ProxySelector {
    private static final String TAG = "ContextualPacProxySelector";
    private static final String SOCKS = "SOCKS ";
    private static final String PROXY = "PROXY ";

    // An unreachable proxy that is returned when the PAC resolution fails.
    // Failing the request when the PAC components are unavailable (e.g. when the PAC script is
    // not downloaded yet) is an intentional behavior for enterprise customers. We may customize
    // this logic in the future to allow bypassing the proxies instead.
    @VisibleForTesting
    public static final List<Proxy> UNREACHABLE_PROXY = List.of(
            new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("0.0.0.0", 0)));

    private final PacKey mPacKey;
    private final MultiPacServiceWrapper mMultiPacServiceWrapper;

    /**
     * ContextualPacProxySelector constructor.
     *
     * @param pacUrl                 PAC URL that stores a PAC script which should be used by
     *                               this proxy selector.
     * @param network                A network that should be used to resolve the URLs on. When not
     *                               provided, equals to the default network of the system server.
     * @param multiPacServiceWrapper A wrapped instance of MultiPacService that is used to resolve
     *                               URLs.
     */
    public ContextualPacProxySelector(
            @NonNull Uri pacUrl,
            @Nullable Network network,
            @NonNull MultiPacServiceWrapper multiPacServiceWrapper) {
        mPacKey = new PacKey(pacUrl, network);
        mMultiPacServiceWrapper = multiPacServiceWrapper;
    }

    @Override
    @NonNull
    public List<Proxy> select(@Nullable URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("URI cannot be null");
        }

        String urlString;
        try {
            // Strip path and username/password from URI so it's not visible to PAC script.
            // This logic is only applied to secure protocols (which HTTP doesn't fall under) - this
            // is consistent PacProxySelector and Chrome implementations. There's also evidence that
            // some customers depend on HTTP schemes not being trimmed
            // (crbug.com/41412888#comment5).
            if (!"http".equalsIgnoreCase(uri.getScheme())) {
                uri = new URI(uri.getScheme(), /*userInfo=*/ null, uri.getHost(),
                        uri.getPort(), /*path=*/ "/", /*query=*/null, /*fragment=*/ null);
            }
            urlString = uri.toURL().toString();
        } catch (URISyntaxException | MalformedURLException e) {
            urlString = uri.getHost();
        }

        if (urlString == null) {
            // ProxySelector interface specifies that an exception should be thrown iff the uri is
            // null. Thus, returning an unreachable proxy.
            return UNREACHABLE_PROXY;
        }

        final String response = mMultiPacServiceWrapper.resolvePacFile(mPacKey, urlString);

        if (response == null) {
            // This case either means that the PAC resolution failed or that the PAC script
            // legitimately returned null. There's no way to differentiate between these two
            // scenarios, so we behave in a more conservative way by failing the request.
            return UNREACHABLE_PROXY;
        }

        return parseResponse(response);
    }

    // This method accepts a standard PAC script response. The response is a list of proxies to be
    // used (either `DIRECT` or a proxy type followed by a semicolon-separated host and port).
    // For example, a string "PROXY proxy1.example.com:8080; PROXY proxy2.example.com:8081; DIRECT"
    // is a valid input to this function. Also see ContextualPacProxySelectorTest for other
    // examples.
    private List<Proxy> parseResponse(String response) {
        String[] split = response.split(";");
        List<Proxy> result = new ArrayList<>();
        for (String s : split) {
            String trimmed = s.trim();
            if (trimmed.equals("DIRECT")) {
                result.add(Proxy.NO_PROXY);
            } else if (trimmed.startsWith(PROXY)) {
                Proxy proxy = proxyFromHostPort(Type.HTTP, trimmed.substring(PROXY.length()));
                if (proxy != null) {
                    result.add(proxy);
                }
            } else if (trimmed.startsWith(SOCKS)) {
                Proxy proxy = proxyFromHostPort(Type.SOCKS, trimmed.substring(SOCKS.length()));
                if (proxy != null) {
                    result.add(proxy);
                }
            }
        }
        if (result.isEmpty()) {
            return UNREACHABLE_PROXY;
        }
        return result;
    }

    @Nullable
    private static Proxy proxyFromHostPort(Proxy.Type type, String hostPortString) {
        // TODO(b/538542806): support IP addresses in this function
        String[] hostPort = hostPortString.split(":");
        if (hostPort.length < 2) {
            Log.d(TAG, "Can't determine host and port: " + hostPortString);
            return null;
        }

        String host = hostPort[0];
        int port;
        try {
            port = Integer.parseInt(hostPort[1]);
        } catch (NumberFormatException e) {
            Log.d(TAG, "Unable to parse proxy port: " + hostPort[1]);
            return null;
        }

        InetSocketAddress inetSocketAddress;
        try {
            inetSocketAddress = InetSocketAddress.createUnresolved(host, port);
        } catch (IllegalArgumentException e) {
            Log.d(TAG, "Failed to create an unresolved socket address");
            return null;
        }

        return new Proxy(type, inetSocketAddress);
    }

    @Override
    public void connectFailed(@Nullable URI uri, @Nullable SocketAddress address,
            @Nullable IOException failure) {
        // TODO(b/524182541): I'm not sure if there's anything that can be done here, other
        //  ProxySelectors also don't implement this method. Investigate possible options here.
    }
}
