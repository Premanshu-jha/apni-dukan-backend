package in.apnidukan.common.notify;

/** Something the super admins should know now, on their admin website browsers (the notifications module sends it). */
public interface TeamAlarm {

    /** Queues it for every super admin with such a browser; own transaction. No phone numbers, names or emails. */
    void superAdmins(String type, String title, String body, String url);
}
