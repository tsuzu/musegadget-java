package musegadget.tests;

import java.util.ArrayList;
import java.util.List;

/**
 * Self-contained test runner (no JUnit). Runs every test class's runAll()
 * and reports a per-class PASS/FAIL summary. Exits non-zero on any failure.
 *
 * Run from the project root so the pairing test vectors resolve at
 * testdata/link_pairing_v5.json.
 */
public final class TestRunner {
    private TestRunner() {}

    private interface Suite {
        void run() throws Exception;
    }

    public static void main(String[] args) {
        List<String> names = new ArrayList<>();
        List<Suite> suites = new ArrayList<>();
        names.add("WireJsonTest");   suites.add(WireJsonTest::runAll);
        names.add("ConfigTest");     suites.add(ConfigTest::runAll);
        names.add("IdentityTest");   suites.add(IdentityTest::runAll);
        names.add("PairingTest");    suites.add(PairingTest::runAll);
        names.add("NoiseTest");      suites.add(NoiseTest::runAll);
        names.add("BleTest");        suites.add(BleTest::runAll);
        names.add("MuseApiTest");    suites.add(MuseApiTest::runAll);
        names.add("StreamingTest");  suites.add(StreamingTest::runAll);
        names.add("LinkClientTest"); suites.add(LinkClientTest::runAll);
        names.add("ExecutorTest");   suites.add(ExecutorTest::runAll);
        names.add("ServiceTest");    suites.add(ServiceTest::runAll);
        names.add("VoiceCallTest");  suites.add(VoiceCallTest::runAll);

        int failed = 0;
        for (int i = 0; i < suites.size(); i++) {
            String name = names.get(i);
            try {
                suites.get(i).run();
                System.out.println("PASS " + name);
            } catch (Throwable t) {
                failed++;
                System.out.println("FAIL " + name + ": " + t);
                t.printStackTrace(System.out);
            }
        }
        System.out.println("== " + (suites.size() - failed) + "/" + suites.size() + " suites passed ==");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
