package cc.panelsd.connect.core.impl.common;

import cc.panelsd.connect.core.CvProgrammer;

import jmri.AddressedProgrammer;
import jmri.AddressedProgrammerManager;
import jmri.GlobalProgrammerManager;
import jmri.ProgListener;
import jmri.Programmer;
import jmri.ProgrammerException;

/**
 * Adapts a JMRI {@link Programmer} to {@link CvProgrammer} without blocking the caller.
 */
public final class JmriCvProgrammer implements CvProgrammer {

    private final Programmer programmer;
    private final Runnable onClose;

    private JmriCvProgrammer(Programmer programmer, Runnable onClose) {
        this.programmer = programmer;
        this.onClose = onClose != null ? onClose : () -> { };
    }

    public static CvProgrammer service(GlobalProgrammerManager manager) {
        if (manager == null || !manager.isGlobalProgrammerAvailable()) {
            return null;
        }
        Programmer programmer = manager.getGlobalProgrammer();
        if (programmer == null) {
            return null;
        }
        return new JmriCvProgrammer(programmer, () -> { });
    }

    public static CvProgrammer ops(AddressedProgrammerManager manager, int address, boolean longAddress) {
        if (manager == null || !manager.isAddressedModePossible()) {
            return null;
        }
        AddressedProgrammer programmer = manager.getAddressedProgrammer(longAddress, address);
        if (programmer == null) {
            return null;
        }
        return new JmriCvProgrammer(programmer, () -> manager.releaseAddressedProgrammer(programmer));
    }

    public static boolean opsAvailable(AddressedProgrammerManager manager) {
        return manager != null && manager.isAddressedModePossible();
    }

    @Override
    public boolean canRead() {
        return programmer.getCanRead();
    }

    @Override
    public boolean canWrite() {
        return programmer.getCanWrite();
    }

    @Override
    public void readCv(int cv, Callback callback) {
        if (!canRead()) {
            callback.onResult("failed", null, "Read not supported");
            return;
        }
        try {
            programmer.readCV(Integer.toString(cv), (value, status) -> finishRead(programmer, callback, value, status));
        } catch (ProgrammerException e) {
            callback.onResult("failed", null, e.getMessage());
        }
    }

    @Override
    public void writeCv(int cv, int value, Callback callback) {
        if (!canWrite()) {
            callback.onResult("failed", null, "Write not supported");
            return;
        }
        try {
            programmer.writeCV(Integer.toString(cv), value, (ignored, status) -> {
                if (status == ProgListener.OK) {
                    callback.onResult("acknowledged", null, null);
                } else {
                    callback.onResult("failed", null, programmer.decodeErrorCode(status));
                }
            });
        } catch (ProgrammerException e) {
            callback.onResult("failed", null, e.getMessage());
        }
    }

    private static void finishRead(Programmer programmer, Callback callback, int value, int status) {
        if (status == ProgListener.OK) {
            callback.onResult("verified", value, null);
        } else {
            callback.onResult("failed", null, programmer.decodeErrorCode(status));
        }
    }

    @Override
    public void close() {
        onClose.run();
    }
}
