package jolt.test;

/** Receives what happens in a test process. */
interface Report {
    /**
     * What the process does next, and for which test, or with the number -1 for none. The time is how long it can take at
     * the least without another report.
     */
    void stage(String description, int number, int index, long seconds);

    /** How many results a test with several has. Earlier results of the test do not count any more. */
    void count(TestList.Declared test, int count);

    /** The index is that of one of several results, or else -1. */
    void passed(TestList.Declared test, int index, String name);

    /** Without an index, the test failed as a whole. */
    void failed(TestList.Declared test, int index, String name, String details);

    /** A failure that belongs to no single test. */
    void problem(String place, String details);

    /** Every selected test was reported, and everything is closed. The flag tells whether there was a failure. */
    void end(boolean failed);
}
