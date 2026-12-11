/*
 * Copyright 2013 Gerhard Klostermeier
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package de.syss.MifareClassicTool.Activities;

import android.content.Intent;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.TagLostException;
import android.nfc.tech.MifareClassic;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import androidx.appcompat.app.AppCompatActivity;

import de.syss.MifareClassicTool.Common;
import de.syss.MifareClassicTool.MCReader;
import de.syss.MifareClassicTool.R;

/** Write a configured dump to a tag presented while this tile is open. */
public class FastCloneActivity extends AppCompatActivity {

    public static final String EXTRA_DUMP_PATH =
            "de.syss.MifareClassicTool.Activity.FastClone.DUMP_PATH";
    public static final String EXTRA_KEY_FILES =
            "de.syss.MifareClassicTool.Activity.FastClone.KEY_FILES";

    private static final String LOG_TAG = FastCloneActivity.class.getSimpleName();
    private static final int WRITE_ATTEMPTS = 3;
    private static final int SESSION_RETRIES = 2;
    private static final int REDISCOVERY_TIMEOUT_MS = 4000;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SparseArray<SparseArray<byte[]>> mDump = new SparseArray<>();
    private final Set<String> mDumpKeys = new LinkedHashSet<>();
    private File mDumpFile;
    private String mKeyFiles;
    private NfcAdapter mNfcAdapter;
    private Tag mInitialTag;
    private TextView mStatus;
    private ProgressBar mProgress;
    private volatile int mScanGeneration;
    private boolean mBusy;
    private CloneSession mSession;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        int padding = Common.dpToPx(30);
        layout.setPadding(padding, padding, padding, padding);

        mStatus = new TextView(this);
        mStatus.setText(R.string.text_fast_clone_present_tag);
        mStatus.setTextSize(22);
        mStatus.setGravity(Gravity.CENTER);
        layout.addView(mStatus);

        mProgress = new ProgressBar(this);
        mProgress.setPadding(0, Common.dpToPx(20), 0, 0);
        mProgress.setVisibility(View.GONE);
        layout.addView(mProgress);

        setContentView(layout);
        setTitle(R.string.title_activity_fast_clone);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Intent intent = getIntent();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mInitialTag = intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag.class);
        }
        String dumpPath = intent.getStringExtra(EXTRA_DUMP_PATH);
        mKeyFiles = intent.getStringExtra(EXTRA_KEY_FILES);
        if (dumpPath == null || dumpPath.isEmpty()) {
            Toast.makeText(this, R.string.info_fast_clone_not_configured,
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        mDumpFile = new File(dumpPath);
        String[] dump = Common.readFileLineByLine(mDumpFile, false, this);
        if (dump == null) {
            Toast.makeText(this, R.string.info_fast_clone_dump_not_found,
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        int error = Common.isValidDump(dump, false);
        if (error == 0) {
            error = parseDump(dump);
        }
        if (error != 0) {
            Common.isValidDumpErrorToast(error, this);
            finish();
            return;
        }
        if (mDump.size() == 0) {
            Toast.makeText(this, R.string.info_nothing_to_write, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        collectDumpKeys(dump, null, mDumpKeys, mDumpKeys);
        mNfcAdapter = NfcAdapter.getDefaultAdapter(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (isFinishing()) {
            return;
        }
        if (mNfcAdapter == null || !mNfcAdapter.isEnabled()) {
            mStatus.setText(R.string.info_fast_clone_enable_nfc);
            return;
        }
        if (!mBusy && mSession == null) {
            mStatus.setText(R.string.text_fast_clone_present_tag);
        }
        int generation = ++mScanGeneration;
        enableDiscovery(generation);
        if (mInitialTag != null) {
            Tag initialTag = mInitialTag;
            mInitialTag = null;
            // Give fresh detections priority over a tag passed by the main menu.
            mHandler.postDelayed(() -> {
                if (mSession == null) {
                    onTagDiscovered(initialTag, generation, false);
                }
            }, 250);
        }
    }

    @Override
    protected void onPause() {
        ++mScanGeneration;
        if (mNfcAdapter != null) {
            mNfcAdapter.disableReaderMode(this);
        }
        super.onPause();
    }

    private boolean isCurrentScan(int generation) {
        return generation == mScanGeneration;
    }

    private void onTagDiscovered(Tag tag, int generation) {
        onTagDiscovered(tag, generation, true);
    }

    private void enableDiscovery(int generation) {
        mNfcAdapter.enableReaderMode(this,
                tag -> runOnUiThread(() -> onTagDiscovered(tag, generation)),
                NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null);
    }

    private void onTagDiscovered(Tag tag, int generation, boolean fresh) {
        if (!isCurrentScan(generation) || mBusy || isFinishing()) {
            return;
        }
        MCReader reader = MCReader.get(tag);
        if (reader == null) {
            mStatus.setText(R.string.info_fast_clone_unsupported_tag);
            return;
        }

        if (mSession != null && !mSession.matches(tag, reader.getSize())) {
            mStatus.setText(R.string.info_fast_clone_same_tag);
            return;
        }
        if (mSession == null) {
            mSession = new CloneSession(tag.getId(), reader.getSize());
        }

        CloneSession session = mSession;
        mBusy = true;
        mStatus.setText(session.verificationKeys == null
                ? R.string.text_fast_clone_check_tag : R.string.text_fast_clone_verify_tag);
        mProgress.setVisibility(View.VISIBLE);
        new Thread(() -> {
            String error = null;
            String retryError = null;
            boolean connected = false;
            try {
                reader.connectOnWorkerThread();
                connected = true;
                if (session.verificationKeys == null) {
                    error = cloneTag(reader, tag, generation, session);
                } else {
                    if (!Arrays.equals(tag.getId(), session.expectedUid)) {
                        throw new CloneVerificationException(
                                getString(R.string.info_fast_clone_uid_unverified));
                    }
                    SparseArray<byte[][]> keys = session.verificationKeys;
                    session.verificationKeys = null;
                    verifyDump(reader, keys, session, generation);
                }
            } catch (IOException | RuntimeException e) {
                if (!connected && !fresh) {
                    error = getString(R.string.text_fast_clone_present_tag);
                } else {
                    Log.w(LOG_TAG, "Fast Clone NFC session failed", e);
                    retryError = e instanceof CloneVerificationException ? e.getMessage()
                            : getString(R.string.info_fast_clone_tag_lost);
                }
            } finally {
                reader.close();
            }
            String result = error;
            String retry = retryError;
            runOnUiThread(() -> finishAttempt(tag, generation, session, result, retry));
        }, "FastClone").start();
    }

    private void finishAttempt(Tag tag, int generation, CloneSession session,
            String error, String retryError) {
        mBusy = false;
        mProgress.setVisibility(View.GONE);
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (!isCurrentScan(generation)) {
            mSession = null;
            mStatus.setText(R.string.text_fast_clone_present_tag);
            return;
        }
        if (retryError != null && session.retries < SESSION_RETRIES) {
            session.retries++;
            rediscoverTag(tag, session, retryError, R.string.text_fast_clone_retrying);
        } else if (error != null || retryError != null) {
            mSession = null;
            mStatus.setText(error != null ? error : retryError);
        } else if (session.verificationKeys != null) {
            rediscoverTag(tag, session,
                    getString(R.string.info_fast_clone_uid_unverified),
                    R.string.text_fast_clone_verify_tag);
        } else {
            mSession = null;
            Toast.makeText(this, R.string.info_write_successful, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void rediscoverTag(Tag tag, CloneSession session, String timeoutMessage, int status) {
        mStatus.setText(status);
        mProgress.setVisibility(View.VISIBLE);
        int nextScan = ++mScanGeneration;
        enableDiscovery(nextScan);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // End the old activation and immediately allow the same UID to be polled.
            try {
                mNfcAdapter.ignore(tag, 0, null, null);
            } catch (SecurityException e) {
                // Android already invalidated the activation. Keep listening for a fresh tag.
                Log.d(LOG_TAG, "Tag activation expired before rediscovery.");
            }
        }
        mHandler.postDelayed(() -> {
            if (isCurrentScan(nextScan) && mSession == session && !mBusy) {
                mProgress.setVisibility(View.GONE);
                mStatus.setText(timeoutMessage);
            }
        }, REDISCOVERY_TIMEOUT_MS);
    }

    private int parseDump(String[] dump) {
        for (int i = 0; i < dump.length;) {
            int sector = Integer.parseInt(dump[i++].substring("+Sector: ".length()));
            int blocks = trailerIndex(sector) + 1;
            if (dump.length - i < blocks) {
                return 1;
            }
            SparseArray<byte[]> data = new SparseArray<>();
            for (int block = 0; block < blocks; block++) {
                String line = dump[i++];
                if (line.indexOf('-') < 0) {
                    data.put(block, Common.hex2Bytes(line));
                }
            }
            if (data.size() > 0) {
                mDump.put(sector, data);
            }
        }
        return 0;
    }

    private static int trailerIndex(int sector) {
        return sector < 32 ? 3 : 15;
    }

    private Set<String> loadKeys(byte[] tagUid) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        LinkedHashSet<String> otherBackupKeys = new LinkedHashSet<>();
        String uid = Common.bytes2Hex(tagUid);
        File[] backups = Common.getFile(Common.DUMPS_DIR).listFiles();
        if (backups != null) {
            for (File backup : backups) {
                if (backup.isFile() && !backup.getAbsoluteFile().equals(mDumpFile.getAbsoluteFile())) {
                    collectDumpKeys(Common.readFileLineByLine(backup, false, this),
                            uid, keys, otherBackupKeys);
                }
            }
        }
        keys.addAll(mDumpKeys);
        keys.add(MCReader.DEFAULT_KEY);
        if (mKeyFiles != null && !mKeyFiles.isEmpty()) {
            for (String path : mKeyFiles.split("\\|")) {
                String[] lines = Common.readFileLineByLine(new File(path), false, this);
                if (lines != null) {
                    for (String line : lines) {
                        addKey(keys, line.split("#", 2)[0].trim());
                    }
                }
            }
        }
        keys.addAll(otherBackupKeys);
        return keys;
    }

    private static void collectDumpKeys(String[] dump, String uid,
            Set<String> matchingKeys, Set<String> otherKeys) {
        if (dump == null) {
            return;
        }
        Set<String> keys = new LinkedHashSet<>();
        boolean matches = false;
        int block = 0;
        int sector = -1;
        for (String line : dump) {
            if (line.matches("\\+Sector: [0-9]{1,2}")) {
                sector = Integer.parseInt(line.substring("+Sector: ".length()));
                block = 0;
                continue;
            }
            if (uid != null && sector == 0 && block == 0 && line.matches("[0-9A-Fa-f]{32}")) {
                matches = line.toUpperCase(Locale.ROOT).startsWith(uid);
            }
            if (sector >= 0 && sector < 40 && block == trailerIndex(sector)
                    && line.length() == 32) {
                addKey(keys, line.substring(0, 12));
                addKey(keys, line.substring(20));
            }
            block++;
        }
        (matches ? matchingKeys : otherKeys).addAll(keys);
    }

    private static void addKey(Set<String> keys, String key) {
        if (key.matches("[0-9A-Fa-f]{12}")) {
            keys.add(key.toUpperCase(Locale.ROOT));
        }
    }

    /** Returns an error to display, or null when the operation completes. */
    private String cloneTag(MCReader reader, Tag tag, int generation, CloneSession session)
            throws IOException {
        int lastSector = mDump.keyAt(mDump.size() - 1);
        if (lastSector >= reader.getSectorCount()) {
            return retryMessage(R.string.info_tag_too_small);
        }
        SparseArray<byte[]> sectorZero = mDump.get(0);
        byte[] manufacturerData = null;
        if (sectorZero != null && sectorZero.get(0) != null) {
            manufacturerData = prepareManufacturerBlock(
                    sectorZero.get(0), tag.getId().length, reader.getSize());
            if (manufacturerData == null) {
                return retryMessage(R.string.info_fast_clone_incompatible_block_zero,
                        tag.getId().length);
            }
        }
        if (session.candidateKeys == null) {
            session.candidateKeys = loadKeys(tag.getId());
        }
        reader.setKeys(session.candidateKeys);
        if (!isCurrentScan(generation)) {
            return null;
        }

        SparseArray<byte[][]> keyMap = new SparseArray<>();
        HashMap<Integer, int[]> positions = new HashMap<>();
        for (int i = 0; i < mDump.size(); i++) {
            if (!isCurrentScan(generation)) {
                return null;
            }
            int sector = mDump.keyAt(i);
            reader.setMappingRange(sector, sector);
            if (reader.buildNextKeyMapPart(false) < 0) {
                throw new IOException("Unable to map tag keys");
            }
            byte[][] keys = reader.getKeyMap().get(sector);
            if (keys == null) {
                return retryMessage(R.string.info_fast_clone_no_sector_key, sector);
            }
            keyMap.put(sector, keys);

            SparseArray<byte[]> blocks = mDump.valueAt(i);
            int[] blockNumbers = new int[blocks.size()];
            for (int j = 0; j < blocks.size(); j++) {
                blockNumbers[j] = blocks.keyAt(j);
            }
            positions.put(sector, blockNumbers);
        }

        HashMap<Integer, HashMap<Integer, Integer>> permissions =
                reader.isWritableOnPositions(positions, keyMap);
        if (permissions == null) {
            throw new IOException("Unable to read tag access conditions");
        }

        ArrayList<BlockWrite> writes = new ArrayList<>();
        BlockWrite manufacturerBlock = null;
        BlockWrite sectorZeroTrailer = null;
        for (int i = 0; i < mDump.size(); i++) {
            if (!isCurrentScan(generation)) {
                return null;
            }
            int sector = mDump.keyAt(i);
            HashMap<Integer, Integer> sectorPermissions = permissions.get(sector);
            if (sectorPermissions == null) {
                return retryMessage(R.string.info_fast_clone_trailer_unreadable, sector);
            }
            SparseArray<byte[]> blocks = mDump.valueAt(i);
            byte[][] keys = keyMap.get(sector);
            for (int j = 0; j < blocks.size(); j++) {
                int block = blocks.keyAt(j);
                boolean trailer = block == trailerIndex(sector);
                boolean manufacturer = sector == 0 && block == 0;
                byte[] data = manufacturer ? manufacturerData : blocks.valueAt(j);
                int permission = sectorPermissions.get(block);
                if (trailer && accessBits(data) == null) {
                    return retryMessage(R.string.info_fast_clone_invalid_access, sector);
                }
                if (blockMatches(reader, sector, block, data, keys)
                        || isVerifiedReadProtectedBlock(reader, session, sector, block)) {
                    session.verifiedBlocks.add(blockPosition(sector, block));
                    continue;
                }

                int keyIndex = writeKeyIndex(permission, keys);
                if (keyIndex < 0 || !canWriteBlock(reader, sector, block, data,
                        permission, keys, keyIndex)) {
                    return retryMessage(R.string.info_fast_clone_block_unwritable, sector, block);
                }
                BlockWrite write = new BlockWrite(sector, block, data, keys[keyIndex], keyIndex == 1);
                if (manufacturer) {
                    manufacturerBlock = write;
                } else if (sector == 0 && trailer) {
                    sectorZeroTrailer = write;
                } else {
                    writes.add(write);
                }
            }
        }

        // A UID change can end the NFC session. Put block 0 last whenever
        // the new sector-zero access conditions allow it to be written.
        if (manufacturerBlock != null && sectorZeroTrailer != null) {
            byte[] data = sectorZeroTrailer.data;
            byte[][] ac = accessBits(data);
            boolean readableB = Common.isKeyBReadable(ac[0][3], ac[1][3], ac[2][3]);
            int permission = Common.getOperationRequirements(ac[0][0], ac[1][0], ac[2][0],
                    Common.Operation.Write, false, readableB);
            byte[][] newKeys = trailerKeys(data);
            int keyIndex = writeKeyIndex(permission, newKeys);
            if (keyIndex >= 0) {
                writes.add(sectorZeroTrailer);
                sectorZeroTrailer = null;
                manufacturerBlock = new BlockWrite(0, 0, manufacturerBlock.data,
                        newKeys[keyIndex], keyIndex == 1);
            }
        }
        if (manufacturerBlock != null) {
            writes.add(manufacturerBlock);
        }
        if (sectorZeroTrailer != null) {
            writes.add(sectorZeroTrailer);
        }

        runOnUiThread(() -> {
            if (isCurrentScan(generation)) {
                mStatus.setText(R.string.dialog_wait_write_tag);
            }
        });
        boolean uidMayHaveChanged = manufacturerData != null
                && !Arrays.equals(tag.getId(), Arrays.copyOf(manufacturerData, tag.getId().length));
        for (BlockWrite write : writes) {
            if (!isCurrentScan(generation)) {
                return null;
            }
            if (write.sector == 0 && write.block == 0) {
                session.expectedUid = Arrays.copyOf(write.data, tag.getId().length);
            }
            if (!writeBlock(reader, write, generation)) {
                throw new CloneVerificationException(getString(
                        R.string.info_fast_clone_write_failed, write.sector, write.block));
            }
            session.verifiedBlocks.add(blockPosition(write.sector, write.block));
            if (write.block == trailerIndex(write.sector)) {
                keyMap.put(write.sector, trailerKeys(write.data));
            }
        }
        if (uidMayHaveChanged) {
            session.expectedUid = Arrays.copyOf(manufacturerData, tag.getId().length);
            session.verificationKeys = keyMap;
        } else {
            verifyDump(reader, keyMap, session, generation);
        }
        return null;
    }

    private void verifyDump(MCReader reader, SparseArray<byte[][]> keyMap,
            CloneSession session, int generation) throws IOException {
        runOnUiThread(() -> {
            if (isCurrentScan(generation)) {
                mStatus.setText(R.string.text_fast_clone_verify_tag);
            }
        });
        for (int i = 0; i < mDump.size() && isCurrentScan(generation); i++) {
            int sector = mDump.keyAt(i);
            SparseArray<byte[]> blocks = mDump.valueAt(i);
            for (int j = 0; j < blocks.size() && isCurrentScan(generation); j++) {
                int block = blocks.keyAt(j);
                byte[] data = blocks.valueAt(j);
                if (sector == 0 && block == 0) {
                    data = prepareManufacturerBlock(data, session.originalUid.length,
                            session.tagSize);
                }
                if (!blockMatches(reader, sector, block, data, keyMap.get(sector))
                        && !isVerifiedReadProtectedBlock(reader, session, sector, block)) {
                    throw new CloneVerificationException(getString(
                            R.string.info_fast_clone_write_failed, sector, block));
                }
            }
        }
    }

    private boolean isVerifiedReadProtectedBlock(MCReader reader, CloneSession session,
            int sector, int block) throws TagLostException {
        int trailer = trailerIndex(sector);
        byte[] desired = mDump.get(sector).get(trailer);
        if (block == trailer || (sector == 0 && block == 0) || desired == null
                || !session.verifiedBlocks.contains(blockPosition(sector, block))) {
            return false;
        }
        byte[][] ac = accessBits(desired);
        if (ac == null) {
            return false;
        }
        int group = sector < 32 ? block : block / 5;
        boolean readableB = Common.isKeyBReadable(ac[0][3], ac[1][3], ac[2][3]);
        int permission = Common.getOperationRequirements(ac[0][group], ac[1][group], ac[2][group],
                Common.Operation.Read, false, readableB);
        return permission == 0 && trailerMatches(reader, sector, trailer, desired, true);
    }

    private static int blockPosition(int sector, int block) {
        return sector * 16 + block;
    }

    static byte[] prepareManufacturerBlock(byte[] block, int uidLength, int tagSize) {
        if (uidLength != 4 && uidLength != 7) {
            return null;
        }
        String hexBlock = Common.bytes2Hex(block);
        if (!Common.isValidBlock0(hexBlock, uidLength, tagSize, true)) {
            return null;
        }

        // Raw dumps do not record UID length. SAK and ATQA are at different
        // offsets in each layout. Reject blocks that also fit the other layout.
        int otherUidLength = uidLength == 4 ? 7 : 4;
        for (int size : new int[]{MifareClassic.SIZE_MINI, MifareClassic.SIZE_1K,
                MifareClassic.SIZE_2K, MifareClassic.SIZE_4K}) {
            if (Common.isValidBlock0(hexBlock, otherUidLength, size, true)) {
                return null;
            }
        }

        byte[] data = block.clone();
        if (uidLength == 4) {
            data[4] = Common.calcBcc(Arrays.copyOf(data, 4));
        }
        return data;
    }

    private String retryMessage(int message, Object... args) {
        return getString(R.string.info_fast_clone_retry, getString(message, args));
    }

    private static int writeKeyIndex(int permission, byte[][] keys) {
        if ((permission == 1 || permission == 3 || permission == 4) && keys[0] != null) {
            return 0;
        }
        if ((permission == 2 || permission == 3 || permission == 5 || permission == 6)
                && keys[1] != null) {
            return 1;
        }
        return -1;
    }

    private boolean canWriteBlock(MCReader reader, int sector, int block, byte[] data,
            int permission, byte[][] keys, int keyIndex) throws TagLostException {
        if (permission == 4 || permission == 5) {
            // Only the keys can change. The access bits and user byte must match.
            byte[] current = readBlock(reader, sector, block, keys[keyIndex], keyIndex == 1);
            return current != null && Arrays.equals(
                    Arrays.copyOfRange(current, 6, 10), Arrays.copyOfRange(data, 6, 10));
        }
        if (permission == 6) {
            // Only the access bits and user byte can change. Confirm both keys.
            return trailerMatches(reader, sector, block, data, false);
        }
        return true;
    }

    private boolean writeBlock(MCReader reader, BlockWrite write, int generation)
            throws TagLostException {
        boolean manufacturer = write.sector == 0 && write.block == 0;
        boolean trailer = write.block == trailerIndex(write.sector);
        for (int attempt = 0; attempt < WRITE_ATTEMPTS && isCurrentScan(generation); attempt++) {
            int result = reader.writeBlock(write.sector, write.block, write.data,
                    write.key, write.useKeyB);
            if (manufacturer && result == 0) {
                // Acknowledgment is the last reliable response when the UID changes.
                return true;
            }
            // Read back even after an I/O error. The tag may have committed the
            // write before we lost the response, especially for a key change.
            if (trailer ? trailerMatches(reader, write.sector, write.block, write.data, true)
                    : Arrays.equals(write.data, readBlock(reader, write.sector, write.block,
                            write.key, write.useKeyB))) {
                return true;
            }
            if (!reader.isConnected()) {
                break;
            }
        }
        return false;
    }

    private boolean blockMatches(MCReader reader, int sector, int block, byte[] desired,
            byte[][] keys) throws TagLostException {
        if (block == trailerIndex(sector)) {
            return trailerMatches(reader, sector, block, desired, true);
        }
        return Arrays.equals(desired, readBlock(reader, sector, block, keys[0], false))
                || (keys[1] != null && Arrays.equals(desired,
                        readBlock(reader, sector, block, keys[1], true)));
    }

    private boolean trailerMatches(MCReader reader, int sector, int block, byte[] desired,
            boolean checkAccess) throws TagLostException {
        byte[][] keys = trailerKeys(desired);
        byte[] current = readBlock(reader, sector, block, keys[0], false);
        if (current == null || (checkAccess && !Arrays.equals(
                Arrays.copyOfRange(current, 6, 10), Arrays.copyOfRange(desired, 6, 10)))) {
            return false;
        }
        byte[][] ac = accessBits(current);
        if (ac == null) {
            return false;
        }
        if (Common.isKeyBReadable(ac[0][3], ac[1][3], ac[2][3])) {
            return Arrays.equals(keys[1], Arrays.copyOfRange(current, 10, 16));
        }
        return reader.authenticateSector(sector, keys[1], true);
    }

    private static byte[][] accessBits(byte[] trailer) {
        return Common.acBytesToACMatrix(Arrays.copyOfRange(trailer, 6, 9));
    }

    private static byte[][] trailerKeys(byte[] trailer) {
        return new byte[][]{Arrays.copyOfRange(trailer, 0, 6),
                Arrays.copyOfRange(trailer, 10, 16)};
    }

    private static byte[] readBlock(MCReader reader, int sector, int block, byte[] key,
            boolean useKeyB) throws TagLostException {
        try {
            byte[] data = reader.readBlock(sector, block, key, useKeyB);
            return data != null && data.length >= 16 ? Arrays.copyOf(data, 16) : null;
        } catch (TagLostException e) {
            throw e;
        } catch (IOException e) {
            // Authentication or access conditions may prevent reading this block.
            return null;
        }
    }

    private static class BlockWrite {
        final int sector;
        final int block;
        final byte[] data;
        final byte[] key;
        final boolean useKeyB;

        BlockWrite(int sector, int block, byte[] data, byte[] key, boolean useKeyB) {
            this.sector = sector;
            this.block = block;
            this.data = data;
            this.key = key;
            this.useKeyB = useKeyB;
        }
    }

    private static class CloneSession {
        final byte[] originalUid;
        final int tagSize;
        final Set<Integer> verifiedBlocks = new HashSet<>();
        Set<String> candidateKeys;
        byte[] expectedUid;
        SparseArray<byte[][]> verificationKeys;
        int retries;

        CloneSession(byte[] originalUid, int tagSize) {
            this.originalUid = originalUid.clone();
            this.tagSize = tagSize;
        }

        boolean matches(Tag tag, int size) {
            byte[] uid = tag.getId();
            return size == tagSize && (Arrays.equals(uid, originalUid)
                    || Arrays.equals(uid, expectedUid));
        }
    }

    private static class CloneVerificationException extends IOException {
        CloneVerificationException(String message) {
            super(message);
        }
    }
}
