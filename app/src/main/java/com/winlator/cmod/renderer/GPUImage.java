package com.winlator.cmod.renderer;

import androidx.annotation.Keep;
import com.winlator.cmod.xserver.Drawable;
import java.nio.ByteBuffer;
import java.util.concurrent.locks.ReentrantLock;

public class GPUImage extends Texture {
    public static final int LOCK_READ = 1;
    public static final int LOCK_WRITE = 2;

    private final Object stateLock = new Object();
    private final ReentrantLock cpuLock = new ReentrantLock();
    private long hardwareBufferPtr;
    private long imageKHRPtr;
    private volatile short stride;
    private static boolean supported = false;

    static {
        System.loadLibrary("winlator");
    }

    public static final class BufferLock implements AutoCloseable {
        public final ByteBuffer data;
        public final short stride;
        private final GPUImage owner;
        private long bufferPtr;
        private boolean closed;

        private BufferLock(GPUImage owner, long bufferPtr, ByteBuffer data, short stride) {
            this.owner = owner;
            this.bufferPtr = bufferPtr;
            this.data = data;
            this.stride = stride;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                if (bufferPtr != 0) {
                    unlockHardwareBuffer(bufferPtr);
                }
            } finally {
                long ptr = bufferPtr;
                bufferPtr = 0;
                try {
                    if (ptr != 0) {
                        destroyHardwareBuffer(ptr);
                    }
                } finally {
                    owner.cpuLock.unlock();
                }
            }
        }
    }

    public static final class MultiBufferLock implements AutoCloseable {
        private final GPUImage[] owners;
        private final long[] refs;
        private final int[] modes;
        private final ByteBuffer[] buffers;
        private final short[] strides;
        private final int count;
        private boolean closed;

        private MultiBufferLock(GPUImage[] owners, long[] refs, int[] modes, ByteBuffer[] buffers, short[] strides, int count) {
            this.owners = owners;
            this.refs = refs;
            this.modes = modes;
            this.buffers = buffers;
            this.strides = strides;
            this.count = count;
        }

        public ByteBuffer bufferFor(GPUImage image) {
            for (int i = 0; i < count; i++) {
                if (owners[i] == image) return buffers[i];
            }
            return null;
        }

        public short strideFor(GPUImage image) {
            for (int i = 0; i < count; i++) {
                if (owners[i] == image) return strides[i];
            }
            return 0;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            closeEntries(owners, refs, buffers, count, count, count);
        }
    }

    private static void closeEntries(GPUImage[] owners, long[] refs, ByteBuffer[] buffers, int lockedCount, int acquiredCount, int lockHeldCount) {
        for (int i = lockedCount - 1; i >= 0; i--) {
            if (buffers[i] != null && refs[i] != 0) {
                try {
                    unlockHardwareBuffer(refs[i]);
                } catch (Throwable ignored) {
                } finally {
                    buffers[i] = null;
                }
            }
        }
        for (int i = acquiredCount - 1; i >= 0; i--) {
            if (refs[i] != 0) {
                long ptr = refs[i];
                refs[i] = 0;
                try {
                    destroyHardwareBuffer(ptr);
                } catch (Throwable ignored) {
                }
            }
        }
        for (int i = lockHeldCount - 1; i >= 0; i--) {
            owners[i].cpuLock.unlock();
        }
    }

    /**
     * Acquires scoped CPU locks for up to 3 GPUImages, coalescing duplicates with combined
     * access flags and ordering lock acquisition by native buffer pointer to avoid deadlocks.
     * Returns null if any requested GPUImage has been destroyed or fails to lock.
     */
    public static MultiBufferLock lockMultiple(GPUImage[] requestedImages, int[] requestedModes) {
        int max = requestedImages.length;
        GPUImage[] owners = new GPUImage[max];
        long[] refs = new long[max];
        int[] modes = new int[max];
        int count = 0;

        try {
            for (int i = 0; i < max; i++) {
                GPUImage img = requestedImages[i];
                if (img == null) continue;
                long ref = img.acquireBufferRef();
                if (ref == 0) {
                    closeEntries(owners, refs, new ByteBuffer[count], 0, count, 0);
                    return null;
                }
                int found = -1;
                for (int j = 0; j < count; j++) {
                    if (refs[j] == ref) {
                        found = j;
                        break;
                    }
                }
                if (found >= 0) {
                    modes[found] |= requestedModes[i];
                    destroyHardwareBuffer(ref);
                } else {
                    owners[count] = img;
                    refs[count] = ref;
                    modes[count] = requestedModes[i];
                    count++;
                }
            }
        } catch (Throwable t) {
            closeEntries(owners, refs, new ByteBuffer[count], 0, count, 0);
            throw t;
        }

        if (count == 0) {
            return new MultiBufferLock(owners, refs, modes, new ByteBuffer[0], new short[0], 0);
        }

        // Strict canonical order by unique native AHardwareBuffer* pointer address.
        for (int i = 1; i < count; i++) {
            GPUImage keyImg = owners[i];
            long keyRef = refs[i];
            int keyMode = modes[i];
            int j = i - 1;
            while (j >= 0 && Long.compareUnsigned(refs[j], keyRef) > 0) {
                owners[j + 1] = owners[j];
                refs[j + 1] = refs[j];
                modes[j + 1] = modes[j];
                j--;
            }
            owners[j + 1] = keyImg;
            refs[j + 1] = keyRef;
            modes[j + 1] = keyMode;
        }

        ByteBuffer[] buffers = new ByteBuffer[count];
        short[] strides = new short[count];
        int lockHeldCount = 0;
        int acquiredCount = count;
        int lockedCount = 0;

        try {
            for (int i = 0; i < count; i++) {
                owners[i].cpuLock.lock();
                lockHeldCount++;
            }

            for (int i = 0; i < count; i++) {
                ByteBuffer buf = owners[i].lockHardwareBuffer(refs[i], modes[i]);
                if (buf == null) {
                    closeEntries(owners, refs, buffers, lockedCount, acquiredCount, lockHeldCount);
                    return null;
                }
                buffers[i] = buf;
                strides[i] = owners[i].stride;
                lockedCount++;
            }

            return new MultiBufferLock(owners, refs, modes, buffers, strides, count);
        } catch (Throwable t) {
            closeEntries(owners, refs, buffers, lockedCount, acquiredCount, lockHeldCount);
            throw t;
        }
    }

    public GPUImage(short width, short height) {
        hardwareBufferPtr = createHardwareBuffer(width, height);
        if (hardwareBufferPtr == 0) {
            System.err.println("Error: Failed to create hardware buffer");
        }
    }

    public GPUImage(int socketFd) {
        hardwareBufferPtr = hardwareBufferFromSocket(socketFd);
        if (hardwareBufferPtr == 0) {
            System.err.println("Error: Failed to create hardware buffer");
        }
    }

    private long acquireBufferRef() {
        synchronized (stateLock) {
            if (hardwareBufferPtr == 0) return 0;
            acquireHardwareBuffer(hardwareBufferPtr);
            return hardwareBufferPtr;
        }
    }

    public BufferLock lock(int accessMode) {
        cpuLock.lock();
        long ref = 0;
        boolean locked = false;
        try {
            ref = acquireBufferRef();
            if (ref == 0) {
                cpuLock.unlock();
                return null;
            }
            ByteBuffer buffer = lockHardwareBuffer(ref, accessMode);
            if (buffer == null) {
                destroyHardwareBuffer(ref);
                cpuLock.unlock();
                return null;
            }
            locked = true;
            return new BufferLock(this, ref, buffer, stride);
        } catch (Throwable t) {
            if (locked) {
                try {
                    unlockHardwareBuffer(ref);
                } catch (Throwable ignored) {
                }
            }
            if (ref != 0) {
                try {
                    destroyHardwareBuffer(ref);
                } catch (Throwable ignored) {
                }
            }
            cpuLock.unlock();
            throw t;
        }
    }

    @Override
    public void allocateTexture(short width, short height, ByteBuffer data) {
        if (isAllocated()) return;
        super.allocateTexture(width, height, null);
        long ref = acquireBufferRef();
        if (ref != 0) {
            long imgPtr = 0;
            try {
                imgPtr = createImageKHR(ref, textureId);
            } finally {
                destroyHardwareBuffer(ref);
            }
            if (imgPtr != 0) {
                synchronized (stateLock) {
                    if (hardwareBufferPtr != 0) {
                        imageKHRPtr = imgPtr;
                    } else {
                        destroyImageKHR(imgPtr);
                    }
                }
            } else {
                System.err.println("Error: Failed to create EGL image");
                long toRelease;
                synchronized (stateLock) {
                    toRelease = hardwareBufferPtr;
                    hardwareBufferPtr = 0;
                }
                if (toRelease != 0) destroyHardwareBuffer(toRelease);
            }
        }
    }

    @Override
    public void updateFromDrawable(Drawable drawable) {
        if (!isAllocated()) allocateTexture(drawable.width, drawable.height, null);
        needsUpdate = false;
    }

    public boolean isValid() {
        synchronized (stateLock) {
            return hardwareBufferPtr != 0 && stride > 0;
        }
    }

    public short getStride() {
        return stride;
    }

    @Keep
    private void setStride(short stride) {
        this.stride = stride;
    }

    @Override
    public void destroy() {
        long imgPtr;
        long bufPtr;
        synchronized (stateLock) {
            imgPtr = imageKHRPtr;
            imageKHRPtr = 0;
            bufPtr = hardwareBufferPtr;
            hardwareBufferPtr = 0;
        }
        if (imgPtr != 0) {
            destroyImageKHR(imgPtr);
        }
        if (bufPtr != 0) {
            destroyHardwareBuffer(bufPtr);
        }
        super.destroy();
    }

    public static boolean isSupported() {
        return supported;
    }

    public static void checkIsSupported() {
        final short size = 8;
        GPUImage gpuImage = new GPUImage(size, size);
        try {
            gpuImage.allocateTexture(size, size, null);
            boolean lockOk = false;
            if (gpuImage.hardwareBufferPtr != 0 && gpuImage.imageKHRPtr != 0) {
                try (BufferLock lock = gpuImage.lock(LOCK_WRITE)) {
                    lockOk = lock != null && lock.data != null && lock.stride > 0;
                }
            }
            supported = gpuImage.hardwareBufferPtr != 0 && gpuImage.imageKHRPtr != 0 && lockOk;
        } finally {
            gpuImage.destroy();
        }
    }

    private native long hardwareBufferFromSocket(int fd);

    private native long createHardwareBuffer(short width, short height);

    private static native void acquireHardwareBuffer(long hardwareBufferPtr);

    private static native void destroyHardwareBuffer(long hardwareBufferPtr);

    private native ByteBuffer lockHardwareBuffer(long hardwareBufferPtr, int accessMode);

    private static native void unlockHardwareBuffer(long hardwareBufferPtr);

    private native long createImageKHR(long hardwareBufferPtr, int textureId);

    private static native void destroyImageKHR(long imageKHRPtr);
}
