package eu.wohlben.qits.cli.bootstrap.platform;

import javax.naming.Context;
import javax.naming.NameNotFoundException;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.InitialDirContext;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * <b>What the zone's own name servers answer</b> (qits-4838). A resolver keeps "no such name" for
 * up to an hour, so a wait for a new record asks the servers that hold the zone, which keep
 * nothing. The JDK's DNS provider, so no library and no helper container.
 */
public class ZoneServers {

    /** The IPv4 addresses each name server of {@code zone} answers for {@code name}, by server. */
    public Map<String, List<String>> addresses(String zone, String name) throws NamingException {
        Map<String, List<String>> answers = new TreeMap<>();
        for (String server : ask("", zone, "NS")) {
            answers.put(server, ask(server, name, "A"));
        }
        return answers;
    }

    /** @param server whom to ask, or empty for this container's own resolver */
    static List<String> ask(String server, String name, String type) throws NamingException {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.dns.DnsContextFactory");
        env.put(Context.PROVIDER_URL, "dns://" + server.replaceAll("\\.$", "") + "/");
        env.put("com.sun.jndi.dns.timeout.initial", "2000");
        env.put("com.sun.jndi.dns.timeout.retries", "2");
        InitialDirContext context = new InitialDirContext(env);
        try {
            Attribute found = context.getAttributes(name + ".", new String[] {type}).get(type);
            List<String> values = new ArrayList<>();
            if (found != null) {
                NamingEnumeration<?> all = found.getAll();
                while (all.hasMore()) {
                    values.add(String.valueOf(all.next()));
                }
            }
            return List.copyOf(values);
        } catch (NameNotFoundException e) {
            return List.of();
        } finally {
            context.close();
        }
    }
}
