/*
 * Copyright 2013 Gerhard Klostermeier
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package de.syss.MifareClassicTool.Activities;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.MifareClassic;
import android.nfc.tech.NfcA;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.Arrays;

import de.syss.MifareClassicTool.Common;
import de.syss.MifareClassicTool.R;

/** Standalone Gen4 GTU UID-length configuration tool. */
public class Gen4UidModeTool extends BasicActivity {

    private static final String LOG_TAG = Gen4UidModeTool.class.getSimpleName();
    private static final byte GEN4_PREFIX = (byte) 0xCF;
    private static final byte GEN4_VERSION = (byte) 0xCC;
    private static final byte GEN4_READ = (byte) 0xCE;
    private static final byte GEN4_WRITE = (byte) 0xCD;
    private static final byte GEN4_UID_LENGTH = 0x68;
    private static final byte GEN4_ATQA_SAK = 0x35;
    private static final int VERIFY_TIMEOUT_MS = 6000;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private EditText mPassword;
    private TextView mStatus;
    private ProgressBar mProgress;
    private Button mSwitchButton;
    private State mState = State.IDLE;
    private byte[] mExpectedUid;
    private byte[] mExpectedBlock0;
    private byte[] mActivePassword;
    private int mModeRetries;

    private enum State { IDLE, ARMED, WORKING, VERIFYING, DONE }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.title_activity_gen4_uid_mode_tool);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = Common.dpToPx(24);
        layout.setPadding(padding, padding, padding, padding);

        TextView intro = new TextView(this);
        intro.setText(R.string.text_gen4_uid_mode_intro);
        intro.setTextSize(17);
        layout.addView(intro);

        mPassword = new EditText(this);
        mPassword.setHint(R.string.text_gen4_password);
        mPassword.setText("00000000");
        mPassword.setSingleLine(true);
        mPassword.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        layout.addView(mPassword);

        mSwitchButton = new Button(this);
        mSwitchButton.setText(R.string.action_gen4_switch_to_4_byte);
        mSwitchButton.setOnClickListener(this::armSwitch);
        layout.addView(mSwitchButton);

        mProgress = new ProgressBar(this);
        mProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        progressParams.gravity = Gravity.CENTER_HORIZONTAL;
        layout.addView(mProgress, progressParams);

        mStatus = new TextView(this);
        mStatus.setTextSize(18);
        mStatus.setGravity(Gravity.CENTER);
        mStatus.setPadding(0, Common.dpToPx(20), 0, 0);
        layout.addView(mStatus);

        setContentView(layout);
    }

    private void armSwitch(View view) {
        String password = mPassword.getText().toString().trim();
        if (!password.matches("[0-9A-Fa-f]{8}")) {
            Toast.makeText(this, R.string.info_gen4_invalid_password,
                    Toast.LENGTH_LONG).show();
            return;
        }
        mActivePassword = Common.hex2Bytes(password);
        mModeRetries = 0;
        mExpectedUid = null;
        mExpectedBlock0 = null;
        mState = State.ARMED;
        mSwitchButton.setEnabled(false);
        mPassword.setEnabled(false);
        mStatus.setText(R.string.text_gen4_present_7_byte);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @SuppressLint("MissingSuperCall")
    @Override
    public void onNewIntent(Intent intent) {
        Tag tag = getTag(intent);
        if (tag == null || mState == State.IDLE || mState == State.DONE) {
            return;
        }
        if (mState == State.ARMED) {
            if (tag.getId().length != 7) {
                showError(R.string.info_gen4_not_7_byte);
                return;
            }
            mState = State.WORKING;
            showProgress(R.string.text_gen4_working);
            new Thread(() -> switchToFourByte(tag), "Gen4UidMode").start();
        } else if (mState == State.VERIFYING) {
            verifySwitchedTag(tag);
        }
    }

    private Tag getTag(Intent intent) {
        if (!NfcAdapter.ACTION_TECH_DISCOVERED.equals(intent.getAction())) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag.class);
        }
        return intent.getParcelableExtra(NfcAdapter.EXTRA_TAG);
    }

    private void switchToFourByte(Tag tag) {
        NfcA nfcA = NfcA.get(tag);
        MifareClassic mifare = MifareClassic.get(tag);
        if (nfcA == null || mifare == null) {
            runOnUiThread(() -> showError(R.string.info_gen4_not_gtu));
            return;
        }
        try {
            nfcA.connect();
            if (!isSupportedVersion(transceive(nfcA, command(GEN4_VERSION)))) {
                throw new Gen4Exception(R.string.info_gen4_not_gtu);
            }

            byte[] currentBlock0 = readBlock0(nfcA);
            byte[] preparedBlock0 = prepareFourByteBlock0(
                    currentBlock0, tag.getId(), mifare.getSize());
            if (preparedBlock0 == null) {
                throw new Gen4Exception(R.string.info_gen4_invalid_block0);
            }

            byte[] writeData = new byte[17];
            System.arraycopy(preparedBlock0, 0, writeData, 1, 16);
            requireAck(transceive(nfcA, command(GEN4_WRITE, writeData)));
            if (!Arrays.equals(preparedBlock0, readBlock0(nfcA))) {
                throw new Gen4Exception(R.string.info_gen4_command_failed);
            }

            mExpectedUid = Arrays.copyOf(preparedBlock0, 4);
            mExpectedBlock0 = preparedBlock0;
            byte[] originalAtqaSak = new byte[]{
                    currentBlock0[8], currentBlock0[9], currentBlock0[7]};
            byte[] preparedAtqaSak = new byte[]{
                    preparedBlock0[6], preparedBlock0[7], preparedBlock0[5]};
            try {
                requireAck(transceive(nfcA, command(GEN4_ATQA_SAK, preparedAtqaSak)));
            } catch (IOException e) {
                restoreSevenByteState(nfcA, currentBlock0, originalAtqaSak);
                throw e;
            }
            try {
                byte[] response = transceive(nfcA,
                        command(GEN4_UID_LENGTH, (byte) 0x00));
                if (!isAck(response)) {
                    restoreSevenByteState(nfcA, currentBlock0, originalAtqaSak);
                    throw new Gen4Exception(R.string.info_gen4_command_failed);
                }
            } catch (IOException e) {
                // Changing anticollision parameters can invalidate the activation
                // before Android receives the acknowledgement. Verification below
                // is authoritative.
                Log.d(LOG_TAG, "UID-length command ended the NFC activation.");
            }
            runOnUiThread(() -> beginVerification(tag));
        } catch (Gen4Exception e) {
            runOnUiThread(() -> showError(e.messageId));
        } catch (IOException | RuntimeException e) {
            Log.w(LOG_TAG, "Gen4 UID mode command failed", e);
            runOnUiThread(() -> showError(R.string.info_gen4_command_failed));
        } finally {
            try {
                nfcA.close();
            } catch (IOException ignored) {
                // Nothing else to close.
            }
        }
    }

    private void beginVerification(Tag oldTag) {
        mState = State.VERIFYING;
        showProgress(R.string.text_gen4_verifying);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                NfcAdapter.getDefaultAdapter(this).ignore(oldTag, 0, null, null);
            } catch (SecurityException e) {
                Log.d(LOG_TAG, "Old tag activation already expired.");
            }
        }
        mHandler.postDelayed(() -> {
            if (mState == State.VERIFYING) {
                mProgress.setVisibility(View.GONE);
                mStatus.setText(R.string.info_gen4_verify_timeout);
            }
        }, VERIFY_TIMEOUT_MS);
    }

    private void verifySwitchedTag(Tag tag) {
        if (tag.getId().length == 7
                && Arrays.equals(Arrays.copyOf(tag.getId(), 4), mExpectedUid)
                && mModeRetries < 2) {
            retryModeCommand(tag);
            return;
        }
        if (tag.getId().length != 4 || !Arrays.equals(tag.getId(), mExpectedUid)) {
            mStatus.setText(R.string.info_gen4_wrong_card);
            return;
        }
        mState = State.WORKING;
        new Thread(() -> {
            NfcA nfcA = NfcA.get(tag);
            try {
                if (nfcA == null) {
                    throw new IOException("NFC-A unavailable");
                }
                nfcA.connect();
                if (!isSupportedVersion(transceive(nfcA, command(GEN4_VERSION)))) {
                    throw new IOException("Gen4 version check failed");
                }
                byte[] block0 = readBlock0(nfcA);
                if (!Arrays.equals(block0, mExpectedBlock0)
                        || !Common.isValidBcc(Arrays.copyOf(block0, 4), block0[4])
                        || (nfcA.getSak() & 0xFF) != (block0[5] & 0xFF)
                        || !Arrays.equals(nfcA.getAtqa(),
                                Arrays.copyOfRange(block0, 6, 8))) {
                    throw new IOException("Block 0 verification failed");
                }
                runOnUiThread(this::showSuccess);
            } catch (IOException | Gen4Exception | RuntimeException e) {
                Log.w(LOG_TAG, "Gen4 post-switch verification failed", e);
                runOnUiThread(() -> showError(R.string.info_gen4_command_failed));
            } finally {
                if (nfcA != null) {
                    try {
                        nfcA.close();
                    } catch (IOException ignored) {
                        // Nothing else to close.
                    }
                }
            }
        }, "Gen4UidVerify").start();
    }

    private void retryModeCommand(Tag tag) {
        mModeRetries++;
        mState = State.WORKING;
        showProgress(R.string.text_gen4_verifying);
        new Thread(() -> {
            NfcA nfcA = NfcA.get(tag);
            try {
                if (nfcA == null) {
                    throw new IOException("NFC-A unavailable");
                }
                nfcA.connect();
                if (!isSupportedVersion(transceive(nfcA, command(GEN4_VERSION)))
                        || !Arrays.equals(readBlock0(nfcA), mExpectedBlock0)) {
                    throw new IOException("Prepared Gen4 state was not retained");
                }
                try {
                    requireAck(transceive(nfcA,
                            command(GEN4_UID_LENGTH, (byte) 0x00)));
                } catch (IOException e) {
                    Log.d(LOG_TAG, "UID-length retry ended the NFC activation.");
                }
                runOnUiThread(() -> beginVerification(tag));
            } catch (IOException | Gen4Exception | RuntimeException e) {
                Log.w(LOG_TAG, "Gen4 UID mode retry failed", e);
                runOnUiThread(() -> showError(R.string.info_gen4_command_failed));
            } finally {
                if (nfcA != null) {
                    try {
                        nfcA.close();
                    } catch (IOException ignored) {
                        // Nothing else to close.
                    }
                }
            }
        }, "Gen4UidRetry").start();
    }

    private byte[] command(byte operation, byte... data) {
        byte[] command = new byte[6 + data.length];
        command[0] = GEN4_PREFIX;
        System.arraycopy(mActivePassword, 0, command, 1, 4);
        command[5] = operation;
        System.arraycopy(data, 0, command, 6, data.length);
        return command;
    }

    private static byte[] transceive(NfcA nfcA, byte[] command) throws IOException {
        return nfcA.transceive(command);
    }

    private byte[] readBlock0(NfcA nfcA) throws IOException, Gen4Exception {
        byte[] response = transceive(nfcA, command(GEN4_READ, (byte) 0x00));
        if (response == null || response.length != 16) {
            throw new Gen4Exception(R.string.info_gen4_command_failed);
        }
        return response;
    }

    private static boolean isSupportedVersion(byte[] response) {
        if (response == null) {
            return false;
        }
        for (int i = 0; i + 1 < response.length; i++) {
            if ((response[i] == 0x03 || response[i] == 0x06)
                    && (response[i + 1] & 0xFF) == 0xA0) {
                return true;
            }
        }
        return false;
    }

    private static void requireAck(byte[] response) throws IOException {
        if (!isAck(response)) {
            throw new IOException("Gen4 command was not acknowledged");
        }
    }

    private static boolean isAck(byte[] response) {
        return response != null && response.length == 1
                && (response[0] & 0x0F) == 0x0A;
    }

    private void restoreSevenByteState(NfcA nfcA, byte[] block0, byte[] atqaSak)
            throws IOException {
        requireAck(transceive(nfcA, command(GEN4_ATQA_SAK, atqaSak)));
        byte[] writeData = new byte[17];
        System.arraycopy(block0, 0, writeData, 1, 16);
        requireAck(transceive(nfcA, command(GEN4_WRITE, writeData)));
        if (!Arrays.equals(block0, readBlock0Unchecked(nfcA))) {
            throw new IOException("Could not restore the original Gen4 block 0");
        }
    }

    private byte[] readBlock0Unchecked(NfcA nfcA) throws IOException {
        byte[] response = transceive(nfcA, command(GEN4_READ, (byte) 0x00));
        if (response == null || response.length != 16) {
            throw new IOException("Could not read Gen4 block 0");
        }
        return response;
    }

    static byte[] prepareFourByteBlock0(byte[] currentBlock0, byte[] sevenByteUid,
            int tagSize) {
        if (currentBlock0 == null || currentBlock0.length != 16
                || sevenByteUid == null || sevenByteUid.length != 7
                || !Arrays.equals(Arrays.copyOf(currentBlock0, 7), sevenByteUid)) {
            return null;
        }
        byte[] prepared = currentBlock0.clone();
        System.arraycopy(sevenByteUid, 0, prepared, 0, 4);
        prepared[4] = Common.calcBcc(Arrays.copyOf(sevenByteUid, 4));
        prepared[5] = currentBlock0[7];
        // Clear the double-size UID bit while preserving the other ATQA bits.
        prepared[6] = (byte) (currentBlock0[8] & 0xBF);
        prepared[7] = currentBlock0[9];
        return Common.isValidBlock0(Common.bytes2Hex(prepared), 4, tagSize, false)
                ? prepared : null;
    }

    private void showProgress(int message) {
        mProgress.setVisibility(View.VISIBLE);
        mStatus.setText(message);
    }

    private void showError(int message) {
        mState = State.IDLE;
        mProgress.setVisibility(View.GONE);
        mStatus.setText(message);
        mSwitchButton.setEnabled(true);
        mPassword.setEnabled(true);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void showSuccess() {
        mState = State.DONE;
        mProgress.setVisibility(View.GONE);
        mStatus.setText(getString(R.string.info_gen4_success,
                Common.bytes2Hex(mExpectedUid)));
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private static class Gen4Exception extends Exception {
        final int messageId;

        Gen4Exception(int messageId) {
            this.messageId = messageId;
        }
    }
}
