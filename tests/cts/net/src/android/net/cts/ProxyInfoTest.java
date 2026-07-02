/*
 * Copyright (C) 2019 The Android Open Source Project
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

package android.net.cts;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.net.ProxyInfo;
import android.net.Uri;
import android.os.Build;

import androidx.test.runner.AndroidJUnit4;
import com.android.testutils.DevSdkIgnoreRule;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.Rule;
import org.junit.rules.TestRule;
import com.android.testutils.filters.CtsNetTestCasesMaxTargetSdk37;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

@RunWith(AndroidJUnit4.class)
public final class ProxyInfoTest {

    @Rule
    public final DevSdkIgnoreRule devSdkIgnoreRule = new DevSdkIgnoreRule();

    private static final String TEST_HOST = "test.example.com";
    private static final int TEST_PORT = 5566;
    private static final Uri TEST_URI = Uri.parse("https://test.example.com");
    // This matches android.net.ProxyInfo#LOCAL_EXCL_LIST
    private static final String LOCAL_EXCL_LIST = "";
    // This matches android.net.ProxyInfo#LOCAL_HOST
    private static final String LOCAL_HOST = "localhost";
    // This matches android.net.ProxyInfo#LOCAL_PORT
    private static final int LOCAL_PORT = -1;

    @Test
    public void testConstructor() {
        final ProxyInfo proxy = new ProxyInfo((ProxyInfo) null);
        checkEmpty(proxy);

        assertEquals(proxy, new ProxyInfo(proxy));
    }

    @Test
    public void testBuildDirectProxy() {
        final ProxyInfo proxy1 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT);

        assertEquals(TEST_HOST, proxy1.getHost());
        assertEquals(TEST_PORT, proxy1.getPort());
        assertArrayEquals(new String[0], proxy1.getExclusionList());
        assertEquals(Uri.EMPTY, proxy1.getPacFileUrl());

        final List<String> exclList = new ArrayList<>();
        exclList.add("localhost");
        exclList.add("*.exclusion.com");
        final ProxyInfo proxy2 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);

        assertEquals(TEST_HOST, proxy2.getHost());
        assertEquals(TEST_PORT, proxy2.getPort());
        assertArrayEquals(exclList.toArray(new String[0]), proxy2.getExclusionList());
        assertEquals(Uri.EMPTY, proxy2.getPacFileUrl());
    }

    @Test
    public void testBuildPacProxy() {
        final ProxyInfo proxy1 = ProxyInfo.buildPacProxy(TEST_URI);

        assertEquals(LOCAL_HOST, proxy1.getHost());
        assertEquals(LOCAL_PORT, proxy1.getPort());
        assertArrayEquals(LOCAL_EXCL_LIST.toLowerCase(Locale.ROOT).split(","),
                proxy1.getExclusionList());
        assertEquals(TEST_URI, proxy1.getPacFileUrl());

        final ProxyInfo proxy2 = ProxyInfo.buildPacProxy(TEST_URI, TEST_PORT);

        assertEquals(LOCAL_HOST, proxy2.getHost());
        assertEquals(TEST_PORT, proxy2.getPort());
        assertArrayEquals(LOCAL_EXCL_LIST.toLowerCase(Locale.ROOT).split(","),
                proxy2.getExclusionList());
        assertEquals(TEST_URI, proxy2.getPacFileUrl());
    }

    @Test
    @CtsNetTestCasesMaxTargetSdk37(reason = "Verifies legacy equals behavior on API 37 or lower")
    public void testEquals_Legacy() {
        // Legacy equals behavior has the following particularities:
        // * If there is a PAC file URL, only the PAC URL and the port are compared.
        //   (Two ProxyInfo objects could be equal even with different hosts, but not
        //   with different ports).
        // * For p1.equals(p2), if the exclusion list of p1 is null, then the exclusion list
        //   of p2 is not compared.
        final List<String> exclList = Arrays.asList("localhost", "*.exclusion.com");
        final ProxyInfo p1 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        final ProxyInfo p2 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT); // exclList is null

        assertFalse(p1.equals(p2));
        // p2's exclList is null, so it ignores p1's exclList
        assertTrue(p2.equals(p1));

        // Legacy behavior: If there is a PAC URL, port must match.
        final ProxyInfo p_pac1 = ProxyInfo.buildPacProxy(TEST_URI, TEST_PORT);
        final ProxyInfo p_pac2 = ProxyInfo.buildPacProxy(TEST_URI, TEST_PORT + 1);
        assertFalse(p_pac1.equals(p_pac2));

        // Identity
        assertTrue(p1.equals(p1));

        // Null and different type
        assertFalse(p1.equals(null));
        assertFalse(p1.equals(new Object()));

        // Port mismatch
        final ProxyInfo p3 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT + 1, exclList);
        assertFalse(p1.equals(p3));

        // Host mismatch
        final ProxyInfo p4 = ProxyInfo.buildDirectProxy(TEST_HOST + "-other", TEST_PORT, exclList);
        assertFalse(p1.equals(p4));

        // PacFileUrl
        final ProxyInfo p5 = ProxyInfo.buildPacProxy(TEST_URI);
        final ProxyInfo p6 = ProxyInfo.buildPacProxy(TEST_URI);
        assertTrue(p5.equals(p6));

        final ProxyInfo p7 = ProxyInfo.buildPacProxy(Uri.parse("https://other.example.com"));
        assertFalse(p5.equals(p7));
        assertFalse(p5.equals(p1));

        // Exact match
        final ProxyInfo p8 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        assertTrue(p1.equals(p8));
    }

    @Test
    @DevSdkIgnoreRule.IgnoreUpTo(Build.VERSION_CODES.CINNAMON_BUN)
    public void testEquals() {
        final List<String> exclList = Arrays.asList("localhost", "*.exclusion.com");
        final ProxyInfo p1 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        final ProxyInfo p2 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT); // exclList is null

        assertFalse(p1.equals(p2));
        // Fixed behavior: p2's exclList is null, which does not match p1's exclList
        assertFalse(p2.equals(p1));

        // If there is a PAC URL, port must match (unchanged from legacy behavior).
        final ProxyInfo p_pac1 = ProxyInfo.buildPacProxy(TEST_URI, TEST_PORT);
        final ProxyInfo p_pac2 = ProxyInfo.buildPacProxy(TEST_URI, TEST_PORT + 1);
        assertFalse(p_pac1.equals(p_pac2));

        // Identity
        assertTrue(p1.equals(p1));

        // Null and different type
        assertFalse(p1.equals(null));
        assertFalse(p1.equals(new Object()));

        // Port mismatch
        final ProxyInfo p3 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT + 1, exclList);
        assertFalse(p1.equals(p3));

        // Host mismatch
        final ProxyInfo p4 = ProxyInfo.buildDirectProxy(TEST_HOST + "-other", TEST_PORT, exclList);
        assertFalse(p1.equals(p4));

        // PacFileUrl
        final ProxyInfo p5 = ProxyInfo.buildPacProxy(TEST_URI);
        final ProxyInfo p6 = ProxyInfo.buildPacProxy(TEST_URI);
        assertTrue(p5.equals(p6));

        final ProxyInfo p7 = ProxyInfo.buildPacProxy(Uri.parse("https://other.example.com"));
        assertFalse(p5.equals(p7));
        assertFalse(p5.equals(p1));

        // Exact match
        final ProxyInfo p8 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        assertTrue(p1.equals(p8));
    }

    @Test
    @CtsNetTestCasesMaxTargetSdk37(reason = "Verifies legacy hashCode behavior on API 37 or lower")
    public void testHashCode_Legacy() {
        final ProxyInfo p1 = ProxyInfo.buildPacProxy(TEST_URI, TEST_PORT);
        final ProxyInfo p2 = ProxyInfo.buildPacProxy(Uri.parse("https://other.example.com"), TEST_PORT);
        // Legacy hashCode ignores PAC URLs
        assertEquals(p1.hashCode(), p2.hashCode());

        final List<String> exclList = Arrays.asList("localhost", "*.exclusion.com");
        final ProxyInfo p3 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        final ProxyInfo p4 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        assertEquals(p3.hashCode(), p4.hashCode());

    }

    @Test
    @DevSdkIgnoreRule.IgnoreUpTo(Build.VERSION_CODES.CINNAMON_BUN)
    public void testHashCode() {
        final ProxyInfo p1 = ProxyInfo.buildPacProxy(TEST_URI, TEST_PORT);

        final List<String> exclList = Arrays.asList("localhost", "*.exclusion.com");
        final ProxyInfo p3 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        final ProxyInfo p4 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        assertEquals(p3.hashCode(), p4.hashCode());

        // Matches exactly across identical PAC constructions
        final ProxyInfo p8 = ProxyInfo.buildPacProxy(TEST_URI, TEST_PORT);
        assertEquals(p1.hashCode(), p8.hashCode());
    }

    @Test
    public void testIsValid() {
        final ProxyInfo proxy1 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT);
        assertTrue(proxy1.isValid());

        // Given empty host
        final ProxyInfo proxy2 = ProxyInfo.buildDirectProxy("", TEST_PORT);
        assertFalse(proxy2.isValid());
        // Given invalid host
        final ProxyInfo proxy3 = ProxyInfo.buildDirectProxy(".invalid.com", TEST_PORT);
        assertFalse(proxy3.isValid());
        // Given invalid port.
        final ProxyInfo proxy4 = ProxyInfo.buildDirectProxy(TEST_HOST, 0);
        assertFalse(proxy4.isValid());
        // Given another invalid port
        final ProxyInfo proxy5 = ProxyInfo.buildDirectProxy(TEST_HOST, 65536);
        assertFalse(proxy5.isValid());
        // Given invalid exclusion list
        final List<String> exclList = new ArrayList<>();
        exclList.add(".invalid.com");
        exclList.add("%.test.net");
        final ProxyInfo proxy6 = ProxyInfo.buildDirectProxy(TEST_HOST, TEST_PORT, exclList);
        assertFalse(proxy6.isValid());
    }

    private void checkEmpty(ProxyInfo proxy) {
        assertNull(proxy.getHost());
        assertEquals(0, proxy.getPort());
        assertNull(proxy.getExclusionList());
        assertEquals(Uri.EMPTY, proxy.getPacFileUrl());
    }
}
