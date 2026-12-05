import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.stream.Collectors;

class Lab4 {
    private static final Path WORK = Path.of(".lab4").toAbsolutePath();
    private static final Path JAVA = Path.of(System.getProperty("java.home"), "bin",
            File.separatorChar == '\\' ? "java.exe" : "java");
    private static final String CENTRAL = "https://repo.maven.apache.org/maven2/";
    private static final String CLUSTER_ID = "cdG4bV24RLqBe43MdpZnmg";
    private static final String LOOPBACK = "127.0.0.1";

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            web(8079, false);
        } else if (args[0].equals("web") && args.length >= 2) {
            boolean lan = args[1].equals("--lan");
            int portArgument = lan ? 2 : 1;
            if (args.length > portArgument + 1) {
                throw new IllegalArgumentException("java Lab4.java web [--lan] [PORT]");
            }
            web(args.length == portArgument ? 8079 : Integer.parseInt(args[portArgument]), lan);
        } else if (args.length >= 2 && args[0].equals("broker")) {
            try {
                int node = Integer.parseInt(args[1]);
                if (args.length == 2) {
                    broker(node, new String[] {LOOPBACK, LOOPBACK, LOOPBACK}, false, false);
                } else if (args.length == 3 && args[2].equals("--cluster")) {
                    broker(node, clusterHosts(), true, false);
                } else if (args.length == 3 && args[2].equals("--gateway")) {
                    broker(node, clusterHosts(), true, true);
                } else if (args.length == 4 && args[2].equals("--lan")) {
                    broker(node, lanHosts(args[3]), true, false);
                } else {
                    throw new IllegalArgumentException("Usage: java Lab4.java broker ID [--cluster | --gateway | --lan HOSTS]");
                }
            } catch (IllegalArgumentException | IOException | IllegalStateException error) {
                System.err.println("Broker " + args[1] + ": " + error.getMessage());
                System.exit(1);
            }
        } else if (args.length == 1 && args[0].equals("gateway")) {
            gateway(clusterHosts());
        } else if (args.length >= 2 && args[0].equals("kafka")) {
            kafkaTool(args[1], Arrays.copyOfRange(args, 2, args.length));
        } else {
            throw new IllegalArgumentException("java Lab4.java [web [--lan] [PORT] | broker 1..3 | gateway | kafka TOOL ARGS...]");
        }
    }

    private static String[] clusterHosts() throws IOException {
        Path config = Path.of("kafka-lan.txt");
        if (!Files.isRegularFile(config)) {
            throw new IOException("Create kafka-lan.txt next to Lab4.java with one line: HOST1,HOST2,HOST3");
        }
        String addresses = Files.readString(config).replaceFirst("^\uFEFF", "").strip();
        if (addresses.split(",", -1).length != 3) {
            throw new IllegalArgumentException("kafka-lan.txt must contain three addresses in broker order: HOST1,HOST2,HOST3");
        }
        return lanHosts(addresses);
    }

    private static String[] lanHosts(String addresses) {
        String[] hosts = addresses.split(",", -1);
        if (hosts.length != 1 && hosts.length != 3) {
            throw new IllegalArgumentException("Specify one host for all brokers or three hosts in broker order");
        }
        for (int i = 0; i < hosts.length; i++) {
            String host = hosts[i].strip();
            if (!host.matches("[a-zA-Z0-9][a-zA-Z0-9.-]*")
                    || host.equals("0.0.0.0") || host.startsWith("127.")
                    || host.equalsIgnoreCase("localhost") || host.equalsIgnoreCase("localhost.")) {
                throw new IllegalArgumentException("Expected a LAN IPv4 address or hostname: " + host);
            }
            hosts[i] = host;
        }
        return hosts.length == 1 ? new String[] {hosts[0], hosts[0], hosts[0]} : hosts;
    }

    private static int brokerPort(int node, boolean lan) {
        return (lan ? 19092 : 9092) + (node - 1) * 100;
    }

    private static int gatewayBackendPort(int node) {
        return brokerPort(node, true) + (node == 1 ? 0 : 1000);
    }

    private static void gateway(String[] hosts) throws IOException {
        try (var broker2 = new ServerSocket(); var broker3 = new ServerSocket()) {
            broker2.bind(new InetSocketAddress(hosts[0], brokerPort(2, true)));
            broker3.bind(new InetSocketAddress(hosts[0], brokerPort(3, true)));
            System.out.printf("Gateway on %s: %d → broker 2, %d → broker 3%n",
                    hosts[0], brokerPort(2, true), brokerPort(3, true));
            Thread.startVirtualThread(() -> forwardConnections(broker3, hosts[2], gatewayBackendPort(3)));
            forwardConnections(broker2, hosts[1], gatewayBackendPort(2));
        }
    }

    private static void forwardConnections(ServerSocket listener, String host, int port) {
        while (!listener.isClosed()) {
            try {
                Socket client = listener.accept();
                Thread.startVirtualThread(() -> forwardConnection(client, host, port));
            } catch (IOException error) {
                if (!listener.isClosed()) throw new java.io.UncheckedIOException(error);
            }
        }
    }

    private static void forwardConnection(Socket client, String host, int port) {
        try (client; var broker = new Socket()) {
            broker.connect(new InetSocketAddress(host, port), 3000);
            Thread outbound = Thread.startVirtualThread(() -> forwardBytes(client, broker));
            forwardBytes(broker, client);
            outbound.join();
        } catch (IOException ignored) {
            // Kafka clients can retry if the target broker is offline.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void forwardBytes(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
            to.shutdownOutput();
        } catch (IOException ignored) {
            // Close both ends so the other copy stops as well.
            closeSocket(from);
            closeSocket(to);
        }
    }

    private static void closeSocket(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The peer may have already closed.
        }
    }

    private static void web(int port, boolean lan) throws Exception {
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Port must be in 1024..65535");
        Path tomcat = install(CENTRAL + "org/apache/tomcat/tomcat/9.0.111/tomcat-9.0.111.zip",
                "apache-tomcat-9.0.111");
        maven("TimeService", "package");

        Path server = WORK.resolve("web");
        for (String dir : List.of("conf", "logs", "temp", "work", "webapps")) {
            Files.createDirectories(server.resolve(dir));
        }
        try (var files = Files.list(tomcat.resolve("conf"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Files.copy(file, server.resolve("conf").resolve(file.getFileName()),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        Path config = server.resolve("conf/server.xml");
        String bindAddress = lan ? "0.0.0.0" : LOOPBACK;
        Files.writeString(config, Files.readString(config)
                .replace("<Server port=\"8005\"", "<Server port=\"-1\"")
                .replace("<Connector port=\"8080\"", "<Connector address=\"" + bindAddress + "\" port=\"" + port + "\""));
        Files.copy(Path.of("TimeService/target/TimeService.war"), server.resolve("webapps/TimeService.war"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        Path chat = server.resolve("webapps/examples");
        Path classes = chat.resolve("WEB-INF/classes");
        Files.createDirectories(classes);
        Files.createDirectories(chat.resolve("websocket"));
        Files.copy(Path.of("ChatWebSocket/web/websocket/chat.xhtml"), chat.resolve("websocket/chat.xhtml"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        String juli = tomcat.resolve("bin/tomcat-juli.jar").toString();
        int compiled = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "17", "-encoding", "UTF-8", "-cp",
                tomcat.resolve("lib/websocket-api.jar") + File.pathSeparator + juli,
                "-d", classes.toString(), "ChatWebSocket/src/java/websocket/chat/ChatAnnotation.java");
        if (compiled != 0) throw new IllegalStateException("Chat compilation failed");
        System.out.println("Chat: http://127.0.0.1:" + port + "/examples/websocket/chat.xhtml");
        if (lan) {
            System.out.println("LAN: use this computer's network IPv4 address in place of 127.0.0.1.");
        }
        run(JAVA.toString(), "-Dcatalina.home=" + tomcat, "-Dcatalina.base=" + server,
                "-Djava.io.tmpdir=" + server.resolve("temp"), "-Dlab4.http.port=" + port,
                "-cp", tomcat.resolve("bin/bootstrap.jar") + File.pathSeparator + juli,
                "org.apache.catalina.startup.Bootstrap", "start");
    }

    private static void maven(String project, String... goals) throws Exception {
        Path maven = install(CENTRAL + "org/apache/maven/apache-maven/3.9.11/apache-maven-3.9.11-bin.zip",
                "apache-maven-3.9.11");
        List<String> command = new ArrayList<>(List.of(
                JAVA.toString(), "-Dmaven.home=" + maven, "-Dclassworlds.conf=" + maven.resolve("bin/m2.conf"),
                "-Dmaven.multiModuleProjectDirectory=" + Path.of(project).toAbsolutePath(), "-cp",
                jarClasspath(maven.resolve("boot")), "org.codehaus.plexus.classworlds.launcher.Launcher",
                "-f", project + "/pom.xml", "--batch-mode", "--no-transfer-progress"));
        command.addAll(List.of(goals));
        run(command.toArray(String[]::new));
    }

    private static Path kafkaHome() throws Exception {
        Files.createDirectories(WORK);
        Path kafka = WORK.resolve("kafka-4.1.2");
        try (var channel = FileChannel.open(WORK.resolve("kafka-4.1.2.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = channel.lock()) {
            Path ready = kafka.resolve(".lab4-installed");
            if (!Files.exists(ready)) {
                maven("Kafka", "--strict-checksums",
                        "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:copy-dependencies",
                        "-DincludeScope=runtime", "-DoutputDirectory=" + kafka.resolve("libs"));
                Files.createFile(ready);
            }
        }
        return kafka;
    }

    private static void broker(int node, String[] hosts, boolean lan, boolean gateway) throws Exception {
        if (node < 1 || node > 3) throw new IllegalArgumentException("Broker number must be 1..3");
        String host = hosts[node - 1];
        if (lan) {
            InetAddress address = InetAddress.getByName(host);
            if (address.isAnyLocalAddress() || address.isLoopbackAddress()
                    || NetworkInterface.getByInetAddress(address) == null) {
                String localAddresses = NetworkInterface.networkInterfaces()
                        .flatMap(NetworkInterface::inetAddresses)
                        .filter(ip -> ip instanceof java.net.Inet4Address && !ip.isLoopbackAddress())
                        .map(InetAddress::getHostAddress)
                        .collect(Collectors.joining(", "));
                throw new IllegalArgumentException("Expected " + host + " on this computer, found IPv4: "
                        + (localAddresses.isEmpty() ? "none" : localAddresses)
                        + ". Check the shared address list and broker number.");
            }
        }
        Path kafka = kafkaHome();
        Path cluster = lan ? WORK.resolve("lan") : WORK;
        Files.createDirectories(cluster);
        Path data = cluster.resolve("node-" + node);
        int port = brokerPort(node, lan);
        Path config = cluster.resolve("broker-" + node + ".properties");
        StringJoiner voters = new StringJoiner(",");
        for (int id = 1; id <= hosts.length; id++) {
            voters.add(id + "@" + hosts[id - 1] + ":" + (brokerPort(id, lan) + 1));
        }
        if (lan) {
            System.out.printf("Broker %d: %s:%d, controller %s:%d%n",
                    node, host, gateway ? gatewayBackendPort(node) : port, host, port + 1);
            System.out.println("KRaft voters: " + voters);
        }
        java.util.Properties settings = new java.util.Properties();
        settings.putAll(Map.ofEntries(
                Map.entry("process.roles", "broker,controller"), Map.entry("node.id", Integer.toString(node)),
                Map.entry("controller.quorum.voters", voters.toString()),
                Map.entry("listeners", "PLAINTEXT://" + host + ":" + port + ",CONTROLLER://" + host + ":" + (port + 1)),
                Map.entry("advertised.listeners", "PLAINTEXT://" + host + ":" + port),
                Map.entry("controller.listener.names", "CONTROLLER"),
                Map.entry("inter.broker.listener.name", "PLAINTEXT"),
                Map.entry("listener.security.protocol.map", "PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT"),
                Map.entry("log.dirs", data.toString()), Map.entry("num.partitions", "3"),
                Map.entry("default.replication.factor", "3"), Map.entry("min.insync.replicas", "2"),
                Map.entry("offsets.topic.replication.factor", "3"), Map.entry("offsets.topic.num.partitions", "3"),
                Map.entry("transaction.state.log.replication.factor", "3"),
                Map.entry("transaction.state.log.min.isr", "2"), Map.entry("auto.create.topics.enable", "false")));
        if (gateway) {
            int internalPort = port + 2000;
            settings.setProperty("listeners", "PLAINTEXT://" + host + ":" + gatewayBackendPort(node)
                    + ",INTERNAL://" + host + ":" + internalPort + ",CONTROLLER://" + host + ":" + (port + 1));
            settings.setProperty("advertised.listeners", "PLAINTEXT://" + hosts[0] + ":" + port
                    + ",INTERNAL://" + host + ":" + internalPort);
            settings.setProperty("inter.broker.listener.name", "INTERNAL");
            settings.setProperty("listener.security.protocol.map",
                    "PLAINTEXT:PLAINTEXT,INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT");
            System.out.printf("Gateway client address: %s:%d, inter-broker address: %s:%d%n",
                    hosts[0], port, host, internalPort);
        }
        if (File.separatorChar == '\\') {
            // Kafka 4.1.2 can stop on Windows when the log cleaner cannot rename an open index.
            settings.setProperty("log.cleaner.enable", "false");
        }
        try (var out = Files.newOutputStream(config)) { settings.store(out, null); }

        if (!Files.exists(data.resolve("meta.properties"))) {
            kafkaJava(kafka, false, "kafka.tools.StorageTool", "format", "-t", CLUSTER_ID, "-c", config.toString());
        }
        kafkaJava(kafka, true, "kafka.Kafka", config.toString());
    }

    private static void kafkaTool(String name, String[] args) throws Exception {
        String mainClass = switch (name) {
            case "topics" -> "org.apache.kafka.tools.TopicCommand";
            case "producer" -> "org.apache.kafka.tools.ConsoleProducer";
            case "consumer" -> "org.apache.kafka.tools.consumer.ConsoleConsumer";
            case "groups" -> "org.apache.kafka.tools.consumer.group.ConsumerGroupCommand";
            default -> throw new IllegalArgumentException("Expected topics, producer, consumer or groups");
        };
        if (args.length >= 1 && args[0].equals("--gateway")) {
            if (args.length < 2 || args[1].contains(",")) {
                throw new IllegalArgumentException("Specify just the gateway host after --gateway");
            }
            String host = lanHosts(args[1])[0];
            args[0] = "--bootstrap-server";
            args[1] = host + ":19092," + host + ":19192," + host + ":19292";
        } else if (args.length >= 1 && args[0].equals("--seed")) {
            if (args.length < 2 || args[1].contains(",")) {
                throw new IllegalArgumentException("Specify just the host of broker 1 after --seed");
            }
            String host = lanHosts(args[1])[0];
            args[0] = "--bootstrap-server";
            args[1] = host + ":" + brokerPort(1, true);
        } else if (args.length >= 2 && args[0].equals("--lan")) {
            String[] hosts = lanHosts(args[1]);
            StringJoiner bootstrap = new StringJoiner(",");
            for (int id = 1; id <= hosts.length; id++) {
                bootstrap.add(hosts[id - 1] + ":" + brokerPort(id, true));
            }
            args[0] = "--bootstrap-server";
            args[1] = bootstrap.toString();
        }
        kafkaJava(kafkaHome(), false, mainClass, args);
    }

    private static void kafkaJava(Path kafka, boolean server, String mainClass, String... args) throws Exception {
        Path logging = Path.of("Kafka/log4j2.xml").toAbsolutePath();
        List<String> command = new ArrayList<>(List.of(JAVA.toString(), "-Xmx384m",
                "-Dlog4j2.configurationFile=" + logging, "-Dlab4.kafka.log.level=" + (server ? "info" : "warn"),
                "-cp", jarClasspath(kafka.resolve("libs")), mainClass));
        command.addAll(List.of(args));
        run(command.toArray(String[]::new));
    }

    private static String jarClasspath(Path libraries) throws IOException {
        String classpath;
        try (var files = Files.list(libraries)) {
            classpath = files.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .map(Path::toString)
                    .collect(Collectors.joining(File.pathSeparator));
        }
        if (classpath.isEmpty()) throw new IOException("No JARs found in " + libraries);
        return classpath;
    }

    private static Path install(String url, String folder) throws Exception {
        Files.createDirectories(WORK);
        Path installed = WORK.resolve(folder);
        try (var channel = FileChannel.open(WORK.resolve(folder + ".lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE); var lock = channel.lock()) {
            Path ready = installed.resolve(".lab4-installed");
            if (Files.exists(ready)) return installed;
            var client = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(30))
                    .followRedirects(HttpClient.Redirect.NORMAL).build();
            String checksum = client.send(request(url + ".sha512"), HttpResponse.BodyHandlers.ofString()).body()
                    .replaceFirst("(?s)^[^\\n]*?:", "").replaceAll("\\s+", "");
            if (!checksum.matches("(?i)[0-9a-f]{128}")) throw new IllegalStateException("Invalid checksum for " + url);
            Path archive = WORK.resolve(url.substring(url.lastIndexOf('/') + 1));
            System.out.println("Downloading " + url);
            var response = client.send(request(url), HttpResponse.BodyHandlers.ofFile(archive));
            if (response.statusCode() != 200) throw new IllegalStateException("Download failed: HTTP " + response.statusCode());
            var hash = MessageDigest.getInstance("SHA-512");
            try (var input = new java.security.DigestInputStream(Files.newInputStream(archive), hash)) {
                input.transferTo(java.io.OutputStream.nullOutputStream());
            }
            if (!HexFormat.of().formatHex(hash.digest()).equalsIgnoreCase(checksum)) {
                throw new IllegalStateException("SHA-512 mismatch for " + archive);
            }
            run("tar", "-xf", archive.toString(), "-C", WORK.toString());
            Files.createFile(ready);
            Files.delete(archive);
            return installed;
        }
    }

    private static HttpRequest request(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofMinutes(5)).build();
    }

    private static void run(String... command) throws Exception {
        Process child = new ProcessBuilder(command).inheritIO().start();
        Thread stop = new Thread(child::destroy);
        Runtime.getRuntime().addShutdownHook(stop);
        int code = child.waitFor();
        Runtime.getRuntime().removeShutdownHook(stop);
        if (code != 0) throw new IllegalStateException("Command exited with " + code + ": " + command[0]);
    }
}
