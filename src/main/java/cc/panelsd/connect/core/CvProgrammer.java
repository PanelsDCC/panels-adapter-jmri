package cc.panelsd.connect.core;

/**
 * One CV read or write against a command station. Callbacks may run on the
 * caller thread or on the programmer's own thread. {@code verified} is only
 * reported by a read. A write that the programmer accepts is {@code acknowledged}.
 */
public interface CvProgrammer {

    boolean canRead();

    boolean canWrite();

    void readCv(int cv, Callback callback);

    void writeCv(int cv, int value, Callback callback);

    /** Drop a programmer that was reserved for this call. Shared programmers no-op. */
    void close();

    interface Callback {
        /**
         * @param status {@code verified}, {@code acknowledged}, {@code failed}, or {@code unknown}
         * @param value  read value, or null
         */
        void onResult(String status, Integer value, String message);
    }
}
