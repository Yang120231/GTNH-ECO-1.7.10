package cn.dancingsnow.neoecoae.platform.ae2.crafting;

import java.lang.reflect.Field;

import appeng.helpers.DualityInterface;
import appeng.helpers.IInterfaceHost;

/** Reflective views of AE2 interface internals used by native batch dispatch. */
public final class NativeProcessingAccess {

    private NativeProcessingAccess() {}

    // The inherited AE2 push routes through its private iHost, not a subclass's GUI-facing getHost().
    private static final class PushHost {

        static final Field FIELD = field();

        private static Field field() {
            try {
                Field f = DualityInterface.class.getDeclaredField("iHost");
                if (f.getType() != IInterfaceHost.class) return null;
                f.setAccessible(true);
                return f;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }
    }

    static IInterfaceHost pushHost(DualityInterface provider) {
        try {
            return PushHost.FIELD == null ? null : (IInterfaceHost) PushHost.FIELD.get(provider);
        } catch (IllegalAccessException unavailable) {
            return null;
        }
    }

    public static boolean isSendBufferEmpty(DualityInterface provider) {
        try {
            var pending = provider.getWaitingToSend();
            return pending == null || pending.isEmpty();
        } catch (RuntimeException | LinkageError unavailable) {
            // Capacity hint after an accepted push; failure must not invalidate that ownership receipt.
            return false;
        }
    }
}
