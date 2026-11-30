package local.androidbackup.adb;

import java.nio.file.Files;
import java.nio.file.Path;

// A portable child process for lifecycle tests. Requires only the test JVM.
public final class ProcessFixture {
    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "echo" -> {
                System.out.print(args[1]);
                System.err.print("fixture error");
                System.exit(9);
            }
            case "binary" -> System.out.write(new byte[] {0, -1, 10, 0});
            case "flood" -> {
                byte[] block = new byte[8192];
                for (int i = 0; i < 64; i++) {
                    System.out.write(block);
                    System.err.write(block);
                }
            }
            case "wait" -> {
                Files.writeString(Path.of(args[1]), Long.toString(ProcessHandle.current().pid()));
                Thread.sleep(60_000);
            }
            default -> throw new IllegalArgumentException();
        }
    }
}
