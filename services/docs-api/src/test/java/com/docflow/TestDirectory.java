package com.docflow;

import com.docflow.directory.UserDirectory;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The user directory for tests: the Keycloak demo realm's people, plus a second director (victor)
 * and a "board" group, so ALL and QUORUM steps have several approvers. Replaces the Keycloak-backed
 * directory in integration tests (KeycloakDirectoryTests covers that one against a fake HTTP server).
 *
 * <p>{@link #leave} takes someone out of every group and role, to simulate membership changing
 * while a review is running.
 */
public class TestDirectory implements UserDirectory {

    record Person(String tenantId, String username, String name, String manager, Set<String> groups, Set<String> roles) {}

    private static final List<Person> PEOPLE = List.of(
            new Person("acme", "alice", "Alice Admin", null, Set.of("board"), Set.of("ADMIN")),
            new Person("acme", "fred", "Fred Finance", "dora", Set.of("finance"), Set.of()),
            new Person("acme", "liam", "Liam Legal", "dora", Set.of("legal"), Set.of()),
            new Person("acme", "lena", "Lena Legal", "dora", Set.of("legal"), Set.of()),
            new Person("acme", "dora", "Dora Director", null, Set.of("directors", "board"), Set.of("DIRECTOR")),
            new Person("acme", "victor", "Victor Director", null, Set.of("directors", "board"), Set.of("DIRECTOR")),
            new Person("acme", "audrey", "Audrey Auditor", null, Set.of(), Set.of("AUDITOR")),
            new Person("acme", "nora", "Nora Nobody", "alice", Set.of(), Set.of()),
            new Person("globex", "gary", "Gary Globex", null, Set.of(), Set.of("ADMIN")),
            new Person("globex", "gwen", "Gwen Globex", "gary", Set.of("finance"), Set.of()));

    private final Set<String> left = ConcurrentHashMap.newKeySet();

    public static String emailOf(String username) {
        return PEOPLE.stream().filter(p -> p.username().equals(username)).findFirst()
                .map(p -> p.username() + "@" + p.tenantId() + ".test").orElseThrow();
    }

    /** {@code username} is no longer in any group or role (until {@link #reset}). */
    public void leave(String username) {
        left.add(username);
    }

    public void reset() {
        left.clear();
    }

    @Override
    public Optional<DirectoryUser> user(String tenantId, String username) {
        return PEOPLE.stream().filter(p -> p.tenantId().equals(tenantId) && p.username().equals(username)).findFirst()
                .map(TestDirectory::toUser);
    }

    @Override
    public List<DirectoryUser> groupMembers(String tenantId, String group) {
        return PEOPLE.stream()
                .filter(p -> p.tenantId().equals(tenantId) && p.groups().contains(group) && !left.contains(p.username()))
                .map(TestDirectory::toUser).toList();
    }

    @Override
    public List<DirectoryUser> roleMembers(String tenantId, String role) {
        return PEOPLE.stream()
                .filter(p -> p.tenantId().equals(tenantId) && p.roles().contains(role) && !left.contains(p.username()))
                .map(TestDirectory::toUser).toList();
    }

    @Override
    public Overview overview(String tenantId) {
        List<Person> people = PEOPLE.stream().filter(p -> p.tenantId().equals(tenantId)).toList();
        return new Overview(people.stream().map(TestDirectory::toUser).sorted(java.util.Comparator.comparing(DirectoryUser::username))
                .toList(),
                PEOPLE.stream().flatMap(p -> p.groups().stream()).distinct().sorted().toList(),
                PEOPLE.stream().flatMap(p -> p.roles().stream()).distinct().sorted().toList());
    }

    private static DirectoryUser toUser(Person p) {
        return new DirectoryUser(p.username(), p.name(), emailOf(p.username()), p.manager());
    }

}
