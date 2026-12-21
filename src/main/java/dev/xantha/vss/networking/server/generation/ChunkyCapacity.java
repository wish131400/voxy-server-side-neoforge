package dev.xantha.vss.networking.server.generation;

/** Capacity, never a rate. Readers see only the published window; the server owns import credits. */
final class ChunkyCapacity {
    private static final long SECTION = 32L * 32 * 32 * Long.BYTES;
    private volatile int window;
    private int importSlots;
    private int importing;

    ChunkyCapacity() {
        Runtime vm = Runtime.getRuntime();
        refresh(vm.maxMemory(), vm.maxMemory() - vm.totalMemory() + vm.freeMemory(), 1, 0, 0);
    }

    void refresh(long heap, long headroom, int sections, int ingest, int saves) {
        // A save pins a WorldSection. Reserve half a section per incoming 16^3 tile
        // for its input and the shared parent levels produced during conversion.
        long backlog = Math.max(0, saves) * SECTION + Math.max(0, ingest) * (SECTION / 2);
        long column = Math.max(1, sections) * (SECTION / 2);
        long budget = Math.min(heap / 8, Math.max(column, headroom / 3));
        long available = Math.max(0, budget - backlog);
        // A small residual queue must not consume the last import credit.
        // Keep the heap cap and leave the scan window unchanged.
        long slots = available / column;
        if (backlog <= column && backlog + column <= heap / 8) slots = Math.max(1, slots);
        importSlots = (int) Math.min(Integer.MAX_VALUE, slots) - importing;
        // Scanning, tickets and packing have a separate allowance. Completed work can
        // drain even after the window shrinks below the current number of tickets.
        window = (int) Math.max(1, Math.min(Integer.MAX_VALUE, available / (1L << 20)));
    }

    int limit(int manual) {
        int capacity = window;
        return manual > 0 ? Math.min(manual, capacity) : capacity;
    }

    boolean full() { return importSlots <= 0; }
    void submitted() { importSlots--; importing++; }
    void completed() { importing--; }
}
