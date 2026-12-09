package local.tabs9.opluscompat;

public final class GatewayCommandsTest {
    public static void main(String[] args) {
        if (!GatewayCommandsTest.class.desiredAssertionStatus()) {
            throw new IllegalStateException("Run GatewayCommandsTest with java -ea");
        }
        GatewayCommands<String> commands = new GatewayCommands<>();
        String a = "phone-A";
        String b = "phone-B";
        assert commands.begin(a);
        assert commands.acknowledge(true) == a;
        assert !commands.begin(a);

        // CLEAR of A returns the same zero byte as a rejected SET. B must wait.
        assert commands.begin(null);
        assert !commands.begin(b);
        assert commands.acknowledge(false) == null;
        assert commands.begin(b);
        assert commands.acknowledge(true) == b;

        // When a superseded SET is rejected, attribute it only to the sent target.
        assert commands.begin(a);
        assert !commands.begin(b);
        assert commands.acknowledge(false) == a;
        assert commands.begin(b);
        assert commands.acknowledge(true) == b;
        assert !commands.awaitingReply();

        // A new daemon socket starts in Bluetooth mode and needs its own SET.
        GatewayCommands<String> reconnected = new GatewayCommands<>();
        assert !reconnected.begin(null);
        assert reconnected.begin(b);
        System.out.println("PASS gateway serialization, rejection, stale clear and reconnect");
    }
}
