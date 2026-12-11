package de.syss.MifareClassicTool;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.nfc.tech.MifareClassic;
import android.os.Bundle;

import java.lang.reflect.Method;
import java.util.Arrays;

/** Device checks for the safety-critical Gen4 block 0 conversion. */
public class Gen4UidModeTest extends Instrumentation {

    private int mChecks;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        Bundle output = new Bundle();
        try {
            Class<?> tool = getTargetContext().getClassLoader().loadClass(
                    "de.syss.MifareClassicTool.Activities.Gen4UidModeTool");
            Method prepare = tool.getDeclaredMethod("prepareFourByteBlock0",
                    byte[].class, byte[].class, int.class);
            prepare.setAccessible(true);

            byte[] uid = hex("04112233445566");
            byte[] original = hex("04112233445566084400101112131415");
            byte[] converted = (byte[]) prepare.invoke(null,
                    original, uid, MifareClassic.SIZE_1K);

            check(converted != null, "valid 7-byte layout converts");
            check(Arrays.equals(Arrays.copyOf(converted, 4), hex("04112233")),
                    "first four UID bytes retained");
            check((converted[4] & 0xFF) == 0x04, "4-byte BCC recalculated");
            check((converted[5] & 0xFF) == 0x08, "SAK retained");
            check(Arrays.equals(Arrays.copyOfRange(converted, 6, 8), hex("0400")),
                    "ATQA changed to single-size UID");
            check(Common.isValidBlock0(Common.bytes2Hex(converted), 4,
                    MifareClassic.SIZE_1K, false), "converted block passes validation");
            check(Arrays.equals(original, hex("04112233445566084400101112131415")),
                    "source block remains unchanged");
            check(prepare.invoke(null, original, hex("04112233445567"),
                    MifareClassic.SIZE_1K) == null, "UID mismatch rejected");

            Activity activity = startActivitySync(new Intent()
                    .setClass(getTargetContext(), tool)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            check(tool.isInstance(activity), "standalone Gen4 tool opens on the phone");
            runOnMainSync(activity::finish);

            output.putString("stream", "\nPassed " + mChecks
                    + " Gen4 UID mode checks on the phone.\n");
            finish(Activity.RESULT_OK, output);
        } catch (Throwable failure) {
            output.putString("stream", "\nFailed after " + mChecks
                    + " checks: " + failure + "\n");
            finish(Activity.RESULT_CANCELED, output);
        }
    }

    private void check(boolean passed, String label) {
        if (!passed) {
            throw new AssertionError(label);
        }
        mChecks++;
        Bundle status = new Bundle();
        status.putString("stream", "\nPASS " + label);
        sendStatus(0, status);
    }

    private static byte[] hex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(
                    value.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }
}
