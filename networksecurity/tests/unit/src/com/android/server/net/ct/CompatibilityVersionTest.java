/*
 * Copyright (C) 2024 The Android Open Source Project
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
package com.android.server.net.ct;

import static com.android.server.net.ct.CertificateTransparencyLogger.CTLogListUpdateState.LOG_LIST_INVALID;
import static com.android.server.net.ct.CertificateTransparencyLogger.CTLogListUpdateState.SUCCESS;
import static com.android.server.net.ct.CertificateTransparencyLogger.CTLogListUpdateState.UNKNOWN_STATE;
import static com.android.server.net.ct.CertificateTransparencyLogger.CTLogListUpdateState.VERSION_ALREADY_EXISTS;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import androidx.test.platform.app.InstrumentationRegistry;

import com.android.server.net.ct.internal.fbs.LogList;

import com.google.flatbuffers.FlatBufferBuilder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Tests for the {@link CompatibilityVersion}. */
@RunWith(JUnit4.class)
public class CompatibilityVersionTest {

    private static final String TEST_VERSION = Config.COMPATIBILITY_VERSION_V3;
    private static final long LOG_LIST_TIMESTAMP = 123456789L;
    private static final String SIGNATURE = "fake_signature";

    private final File mTestDir =
            InstrumentationRegistry.getInstrumentation().getContext().getFilesDir();

    private CompatibilityVersion mCompatVersion;
    private String mLogListFileName;

    @Before
    public void setUp() {
        CompatibilityVersion.setRootDirectoryForTesting(mTestDir);
        mCompatVersion =
                new CompatibilityVersion(
                        TEST_VERSION, Config.URL_SIGNATURE_V3, Config.URL_LOG_LIST_V3);
        mLogListFileName = mCompatVersion.getLogsFile().getName();
    }

    @After
    public void tearDown() {
        mCompatVersion.delete();
    }

    @Test
    public void testCompatibilityVersion_versionDirectory_setupSuccessful() {
        File versionDir = mCompatVersion.getVersionDir();

        assertThat(versionDir.exists()).isFalse();
        assertThat(versionDir.getAbsolutePath()).startsWith(mTestDir.getAbsolutePath());
        assertThat(versionDir.getAbsolutePath()).endsWith(TEST_VERSION);
    }

    @Test
    public void testCompatibilityVersion_symlink_setupSuccessful() {
        File dirSymlink = mCompatVersion.getLogsDirSymlink();

        assertThat(dirSymlink.exists()).isFalse();
        assertThat(dirSymlink.getAbsolutePath())
                .startsWith(mCompatVersion.getVersionDir().getAbsolutePath());
    }

    @Test
    public void testCompatibilityVersion_logsFile_setupSuccessful() {
        File logsFile = mCompatVersion.getLogsFile();

        assertThat(logsFile.exists()).isFalse();
        assertThat(logsFile.getAbsolutePath())
                .startsWith(mCompatVersion.getLogsDirSymlink().getAbsolutePath());
    }

    @Test
    public void testCompatibilityVersion_installSuccessful_keepsStatusDetails() throws Exception {
        byte[] logList = makeLogList(/* majorVersion= */ 1, /* minorVersion= */ 2);
        LogListUpdateStatus.Builder builder =
                LogListUpdateStatus.builder().setSignature(SIGNATURE).setState(UNKNOWN_STATE);

        mCompatVersion.install(logList, builder);

        assertThat(builder.build())
                .isEqualTo(
                        LogListUpdateStatus.builder()
                                .setSignature(SIGNATURE)
                                .setLogListTimestamp(LOG_LIST_TIMESTAMP)
                                // Ensure the state is correctly overridden to SUCCESS
                                .setState(SUCCESS)
                                .build());
    }

    @Test
    public void testCompatibilityVersion_installSuccessful() throws Exception {
        byte[] logList = makeLogList(/* majorVersion= */ 1, /* minorVersion= */ 2);
        LogListUpdateStatus.Builder builder = LogListUpdateStatus.builder();

        mCompatVersion.install(logList, builder);

        assertThat(builder.build()).isEqualTo(getSuccessfulUpdateStatus(LOG_LIST_TIMESTAMP));
        File logListFile = mCompatVersion.getLogsFile();
        assertThat(logListFile.exists()).isTrue();
        assertThat(logListFile.getCanonicalPath())
                .isEqualTo(
                        // <path-to-test-files>/v3/logs-1.2/log_list.ctfb
                        new File(
                                        new File(
                                                mCompatVersion.getVersionDir(),
                                                CompatibilityVersion.LOGS_DIR_PREFIX + "1.2"),
                                        mLogListFileName)
                                .getCanonicalPath());
        assertThat(logListFile.getAbsolutePath())
                .isEqualTo(
                        // <path-to-test-files>/v3/current/log_list.ctfb
                        new File(
                                        new File(
                                                mCompatVersion.getVersionDir(),
                                                CompatibilityVersion.CURRENT_LOGS_DIR_SYMLINK_NAME),
                                        mLogListFileName)
                                .getAbsolutePath());
    }

    @Test
    public void testCompatibilityVersion_deleteSuccessfully() throws Exception {
        LogListUpdateStatus.Builder builder = LogListUpdateStatus.builder();
        mCompatVersion.install(
                makeLogList(/* majorVersion= */ 1, /* minorVersion= */ 2), builder);
        assertThat(builder.build()).isEqualTo(getSuccessfulUpdateStatus(LOG_LIST_TIMESTAMP));

        mCompatVersion.delete();

        assertThat(mCompatVersion.getLogsFile().exists()).isFalse();
    }

    @Test
    public void testCompatibilityVersion_invalidLogList() throws Exception {
        LogListUpdateStatus.Builder builder = LogListUpdateStatus.builder();

        mCompatVersion.install("not_a_valid_list".getBytes(), builder);

        assertThat(builder.build())
                .isEqualTo(LogListUpdateStatus.builder().setState(LOG_LIST_INVALID).build());
        assertThat(mCompatVersion.getLogsFile().exists()).isFalse();
    }

    @Test
    public void testCompatibilityVersion_incompleteVersionExists_replacesOldVersion()
            throws Exception {
        String existingVersion = "6.6";
        File existingLogDir =
                new File(
                        mCompatVersion.getVersionDir(),
                        CompatibilityVersion.LOGS_DIR_PREFIX + existingVersion);
        assertThat(existingLogDir.mkdirs()).isTrue();
        File logsListFile = new File(existingLogDir, mLogListFileName);
        assertThat(logsListFile.createNewFile()).isTrue();

        byte[] newLogList = makeLogList(/* majorVersion= */ 6, /* minorVersion= */ 6);
        LogListUpdateStatus.Builder builder = LogListUpdateStatus.builder();
        mCompatVersion.install(newLogList, builder);

        assertThat(builder.build()).isEqualTo(getSuccessfulUpdateStatus(LOG_LIST_TIMESTAMP));
        assertThat(readAsBytes(logsListFile)).isEqualTo(newLogList);
    }

    @Test
    public void testCompatibilityVersion_versionAlreadyExists_earlierTimestamp_installFails()
            throws Exception {
        long existingTimestamp = 123456L;
        byte[] existingLogList =
                makeLogList(/* majorVersion= */ 6, /* minorVersion= */ 6, existingTimestamp);
        LogListUpdateStatus.Builder firstUpdateBuilder = LogListUpdateStatus.builder();
        mCompatVersion.install(existingLogList, firstUpdateBuilder);
        assertThat(firstUpdateBuilder.build())
                .isEqualTo(getSuccessfulUpdateStatus(existingTimestamp));

        LogListUpdateStatus.Builder secondUpdateBuilder = LogListUpdateStatus.builder();
        mCompatVersion.install(
                makeLogList(
                        /* majorVersion= */ 6,
                        /* minorVersion= */ 6,
                        existingTimestamp - 1),
                secondUpdateBuilder);

        assertThat(secondUpdateBuilder.build())
                .isEqualTo(
                        LogListUpdateStatus.builder()
                                .setState(VERSION_ALREADY_EXISTS)
                                .setLogListTimestamp(existingTimestamp - 1)
                                .build());
        assertThat(readAsBytes(mCompatVersion.getLogsFile())).isEqualTo(existingLogList);
    }

    @Test
    public void testCompatibilityVersion_versionAlreadyExists_laterTimestamp_installSucceeds()
            throws Exception {
        long existingTimestamp = 123456L;
        byte[] existingLogList =
                makeLogList(/* majorVersion= */ 6, /* minorVersion= */ 6, existingTimestamp);
        LogListUpdateStatus.Builder firstUpdateBuilder = LogListUpdateStatus.builder();
        mCompatVersion.install(existingLogList, firstUpdateBuilder);
        assertThat(firstUpdateBuilder.build())
                .isEqualTo(getSuccessfulUpdateStatus(existingTimestamp));

        byte[] newLogList =
                makeLogList(
                        /* majorVersion= */ 6, /* minorVersion= */ 6, existingTimestamp + 1);
        LogListUpdateStatus.Builder secondUpdateBuilder = LogListUpdateStatus.builder();
        mCompatVersion.install(newLogList, secondUpdateBuilder);

        assertThat(secondUpdateBuilder.build())
                .isEqualTo(getSuccessfulUpdateStatus(existingTimestamp + 1));
        assertThat(readAsBytes(mCompatVersion.getLogsFile())).isEqualTo(newLogList);
    }

    @Test
    public void testCompatibilityVersion_installWithStaleTempSymlink_recoversAndSucceeds()
            throws Exception {
        // Create a stale real directory named "new_symlink" where the temp symlink will be created
        File staleSymlink = new File(mCompatVersion.getVersionDir(), "new_symlink");
        assertThat(staleSymlink.mkdirs()).isTrue();

        byte[] logList = makeLogList(/* majorVersion= */ 1, /* minorVersion= */ 2);
        LogListUpdateStatus.Builder builder = LogListUpdateStatus.builder();
        mCompatVersion.install(logList, builder);

        assertThat(builder.build()).isEqualTo(getSuccessfulUpdateStatus(LOG_LIST_TIMESTAMP));
    }

    @Test
    // Test the situation described in b/513384388.
    public void testCompatibilityVersion_downgradeAttack_installFails()
            throws Exception {
        long firstTimestamp = 2000L;
        byte[] firstLogList =
                makeLogList(/* majorVersion= */ 1, /* minorVersion= */ 2, firstTimestamp);
        LogListUpdateStatus.Builder updateStatusBuilder = LogListUpdateStatus.builder();
        mCompatVersion.install(firstLogList, updateStatusBuilder);
        assertThat(updateStatusBuilder.build())
                .isEqualTo(getSuccessfulUpdateStatus(firstTimestamp));

        // Now install a newer version
        long secondTimestamp = 3000L;
        byte[] secondLogList =
                makeLogList(/* majorVersion= */ 1, /* minorVersion= */ 3, secondTimestamp);
        updateStatusBuilder = LogListUpdateStatus.builder();
        mCompatVersion.install(secondLogList, updateStatusBuilder);
        assertThat(updateStatusBuilder.build())
                .isEqualTo(getSuccessfulUpdateStatus(secondTimestamp));

        // Verify that the first version directory was deleted
        File firstLogDir =
                new File(
                        mCompatVersion.getVersionDir(),
                        CompatibilityVersion.LOGS_DIR_PREFIX + "1.2");
        assertThat(firstLogDir.exists()).isFalse();

        // Now try to replay the first version (downgrade)
        updateStatusBuilder = LogListUpdateStatus.builder();
        mCompatVersion.install(firstLogList, updateStatusBuilder);

        assertThat(updateStatusBuilder.build())
                .isEqualTo(
                        LogListUpdateStatus.builder()
                                .setState(VERSION_ALREADY_EXISTS)
                                .setLogListTimestamp(firstTimestamp)
                                .build());

        // Ensure the current logs file is still the second one
        assertThat(readAsBytes(mCompatVersion.getLogsFile())).isEqualTo(secondLogList);
    }

    @Test
    public void testCompatibilityVersion_installMock_success() throws Exception {
        long timestamp = 123456789L;

        // Verifies that installMock successfully installs a mock log list.
        mCompatVersion.installMock(timestamp);

        File logListFile = mCompatVersion.getLogsFile();
        assertThat(logListFile.exists()).isTrue();
        // installMock hardcodes versionMajor=1 and versionMinor=1, so the directory should be
        // logs-1.1
        assertThat(logListFile.getCanonicalPath())
                .isEqualTo(
                        new File(
                                        new File(
                                                mCompatVersion.getVersionDir(),
                                                CompatibilityVersion.LOGS_DIR_PREFIX + "1.1"),
                                        mLogListFileName)
                                .getCanonicalPath());
    }

    @Test
    public void testCompatibilityVersion_installMock_failsWhenOlderTimestamp() throws Exception {
        long existingTimestamp = 2000L;
        mCompatVersion.installMock(existingTimestamp);

        // Verifies that installMock throws an exception if the installation fails
        // (e.g., older timestamp).
        long olderTimestamp = 1000L;
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> mCompatVersion.installMock(olderTimestamp));

        assertThat(exception).hasMessageThat().contains("Install of mock log list failed.");
    }

    private static byte[] makeLogList(int majorVersion, int minorVersion) {
        return makeLogList(majorVersion, minorVersion, LOG_LIST_TIMESTAMP);
    }

    private static byte[] makeLogList(int majorVersion, int minorVersion, long timestamp) {
        FlatBufferBuilder builder = new FlatBufferBuilder();
        int offset = LogList.createLogList(builder, majorVersion, minorVersion, timestamp, 0);
        builder.finish(offset);
        return builder.sizedByteArray();
    }

    private static LogListUpdateStatus getSuccessfulUpdateStatus(long timestamp) {
        return LogListUpdateStatus.builder()
                 .setState(SUCCESS)
                 .setLogListTimestamp(timestamp)
                 .build();
    }

    private static byte[] readAsBytes(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return in.readAllBytes();
        }
    }
}
