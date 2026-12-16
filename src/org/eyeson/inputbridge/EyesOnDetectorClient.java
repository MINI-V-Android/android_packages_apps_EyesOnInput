package org.eyeson.inputbridge;

import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import com.miniv.ai.EyesOnDetectionResult;
import com.miniv.ai.IMINIVAIService;

import java.io.FileDescriptor;
import java.io.IOException;

final class EyesOnDetectorClient {
    private static final int SIDE = 640;
    private final int[] pixels = new int[SIDE * SIDE];
    private final byte[] rgba = new byte[pixels.length * 4];

    EyesOnDetectionResult detect(HttpJpegSource.Frame frame, Bitmap preview) throws IOException {
        IBinder binder = ServiceManager.checkService("miniv_ai");
        if (binder == null) return null;
        Bitmap scaled = Bitmap.createScaledBitmap(preview, SIDE, SIDE, true);
        try {
            scaled.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE);
        } finally {
            if (scaled != preview) scaled.recycle();
        }
        for (int i = 0; i < pixels.length; i++) {
            int pixel = pixels[i];
            rgba[i * 4] = (byte) (pixel >> 16);
            rgba[i * 4 + 1] = (byte) (pixel >> 8);
            rgba[i * 4 + 2] = (byte) pixel;
            rgba[i * 4 + 3] = (byte) 255;
        }
        try (ParcelFileDescriptor fd = toMemfd("eyeson-rgba", rgba)) {
            return IMINIVAIService.Stub.asInterface(binder).submitEyesOnFrame(
                    frame.streamId, frame.frameId, frame.sourceReadyUs, frame.receivedNs, fd);
        } catch (RemoteException error) {
            throw new IOException("EyesOn detector IPC failed", error);
        }
    }

    static ParcelFileDescriptor toMemfd(String name, byte[] bytes) throws IOException {
        try {
            FileDescriptor memory = Os.memfd_create(name, OsConstants.MFD_CLOEXEC);
            try {
                int offset = 0;
                while (offset < bytes.length) {
                    int count = Os.write(memory, bytes, offset, bytes.length - offset);
                    if (count <= 0) throw new IOException("Could not write EyesOn frame");
                    offset += count;
                }
                return ParcelFileDescriptor.dup(memory);
            } finally {
                Os.close(memory);
            }
        } catch (ErrnoException error) {
            throw new IOException("Could not create EyesOn frame buffer", error);
        }
    }
}
