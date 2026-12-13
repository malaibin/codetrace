// Independently compiled business rules. Each release has a Git revision.
public final class Policy {
    public static int ticketReadTimeoutMs() {
        return 1200;
    }
    public static boolean autoIssue(String channel) {
        return channel.equals("WEB") || channel.equals("APP");
    }
    public static boolean holdConnectionDuringLookup() {
        return false;
    }
}
