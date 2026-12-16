package org.eyeson.inputbridge;

import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import com.miniv.ai.IMINIVAIService;

import java.io.FileDescriptor;
import java.io.IOException;

final class EyesOnDetectorClient {
    private static final int SIDE = 640;
    private final int[] pixels = new int[SIDE * SIDE];
    private final byte[] rgba = new byte[pixels.length * 4];

    Bundle detect(HttpJpegSource.Frame frame, Bitmap preview) throws IOException {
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
        try {
            FileDescriptor memory = Os.memfd_create("eyeson-rgba", OsConstants.MFD_CLOEXEC);
            try {
                int offset = 0;
                while (offset < rgba.length) {
                    int count = Os.write(memory, rgba, offset, rgba.length - offset);
                    if (count <= 0) throw new IOException("Could not write EyesOn frame");
                    offset += count;
                }
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.dup(memory)) {
                    return IMINIVAIService.Stub.asInterface(binder).submitEyesOnFrame(
                            frame.streamId, frame.frameId, frame.sourceReadyUs, frame.receivedNs, fd);
                }
            } finally {
                Os.close(memory);
            }
        } catch (ErrnoException | RemoteException error) {
            throw new IOException("EyesOn detector IPC failed", error);
        }
    }
}
