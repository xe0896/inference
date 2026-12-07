package inference;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import io.github.cdimascio.dotenv.Dotenv;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;

public class InferenceDatabase {
   private static final Logger logger = Logger.getLogger(InferenceDatabase.class.getName());
   private static String DB_PASSWORD;
   private static String DB_URL;

   private static final int NOT_FOUND = 404;
   private static final int UNAUTHORISED = 401;
   private static final int CONFLICT = 409;

   private Server server;

   record Auth(String username, String password) {
   }

   public static String jsonRequest(byte[] jsonBytes) {
      return new String(jsonBytes, StandardCharsets.UTF_8).trim();
   }

   public static void initialise(Connection conn) throws Exception {
      try (InputStream in = InferenceDatabase.class
            .getResourceAsStream("/schema.sql")) {

         if (in == null) {
            throw new FileNotFoundException("schema.sql not found");
         }

         String sql = new String(
               in.readAllBytes(),
               StandardCharsets.UTF_8);

         try (Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
         }
      }
   }

   public static byte[] generateSalt() {
      SecureRandom random = new SecureRandom();
      byte[] salt = new byte[16];
      random.nextBytes(salt);
      return salt;
   }

   public static String sha256(String input) {
      try {
         // Get an instance of the MessageDigest for SHA-256
         MessageDigest digest = MessageDigest.getInstance("SHA-256");

         // Convert the string to bytes (required for hashing)
         byte[] encodedHash = digest.digest(
               input.getBytes(StandardCharsets.UTF_8));

         // Convert the byte array into a hexadecimal string for display
         StringBuilder hexString = new StringBuilder(2 * encodedHash.length);
         for (byte b : encodedHash) {
            String hex = Integer.toHexString(0xff & b);
            if (hex.length() == 1) {
               hexString.append('0');
            }
            hexString.append(hex);
         }
         return hexString.toString();

      } catch (NoSuchAlgorithmException e) {
         // This exception should rarely happen in standard Java environments
         throw new RuntimeException("SHA-256 algorithm not found", e);
      }
   }

   static class StatImpl extends StatServiceGrpc.StatServiceImplBase {
      static String statQuery = "SELECT * FROM statistics WHERE id = ?";

      static String updateTokens = """
            UPDATE statistics
            SET prompt_tokens = prompt_tokens + ?,
                completion_tokens = completion_tokens + ?
            WHERE id = ?
            """;

      static String updateRequests = """
               UPDATE statistics
               SET requests = requests + ?
               WHERE id = ?
            """;

      static String updateCompactions = """
               UPDATE statistics
               SET compactions = compactions + ?
               WHERE id = ?
            """;

      static String updateCtxLength = """
               UPDATE statistics
               SET context_length = context_length + ?
               WHERE id = ?
            """;

      @Override
      public void updateTokens(Statistic statistic, StreamObserver<Status> responseObserver) {
         Tokens token = statistic.getTokens();
         UUID id = UUID.fromString(statistic.getId().getUuid());
         int completionTokens = token.getCompletionTokens();
         int promptTokens = token.getPromptTokens();

         try (Connection conn = DriverManager.getConnection(DB_URL, "postgres", DB_PASSWORD)) {
            PreparedStatement updateTokensPs = conn.prepareStatement(updateTokens);
            updateTokensPs.setInt(1, promptTokens);
            updateTokensPs.setInt(2, completionTokens);
            updateTokensPs.setObject(3, id);
            updateTokensPs.executeUpdate();
            responseObserver.onNext(Status.newBuilder().setStatus(200).build());
            responseObserver.onCompleted();
         } catch (SQLException e) {
            System.err.println("Database error: " + e.getMessage());
            throw new RuntimeException();
         }
      }

      @Override
      public void updateMessageRequests(inference.UUID id, StreamObserver<Status> responseObserver) {
         UUID uuid = UUID.fromString(id.getUuid());
         try (Connection conn = DriverManager.getConnection(DB_URL, "postgres", DB_PASSWORD)) {
            PreparedStatement updateRequestsPs = conn.prepareStatement(updateRequests);
            updateRequestsPs.setInt(1, 1);
            updateRequestsPs.setObject(2, uuid);
            updateRequestsPs.executeUpdate();
            responseObserver.onNext(Status.newBuilder().setStatus(200).build());
            responseObserver.onCompleted();
         } catch (SQLException e) {
            System.err.println("Database error: " + e.getMessage());
            throw new RuntimeException();
         }

      }

      @Override
      public void updateCompactions(inference.UUID id, StreamObserver<Status> responseObserver) {
         UUID uuid = UUID.fromString(id.getUuid());

         try (Connection conn = DriverManager.getConnection(DB_URL, "postgres", DB_PASSWORD)) {
            PreparedStatement updateCompactionsPs = conn.prepareStatement(updateCompactions);
            updateCompactionsPs.setInt(1, 1);
            updateCompactionsPs.setObject(2, uuid);
            updateCompactionsPs.executeUpdate();
            responseObserver.onNext(Status.newBuilder().setStatus(200).build());
            responseObserver.onCompleted();
         } catch (SQLException e) {
            System.err.println("Database error: " + e.getMessage());
            throw new RuntimeException();
         }
      }

      @Override
      public void updateContextLength(Statistic statistic, StreamObserver<Status> responseObserver) {
         ContextLength contextLength = statistic.getContextLength();
         UUID id = UUID.fromString(statistic.getId().getUuid());
         int intCtxLength = contextLength.getContextLength();

         try (Connection conn = DriverManager.getConnection(DB_URL, "postgres", DB_PASSWORD)) {
            PreparedStatement updateCtxLengthPs = conn.prepareStatement(updateCtxLength);
            updateCtxLengthPs.setInt(1, intCtxLength);
            updateCtxLengthPs.setObject(2, id);
            updateCtxLengthPs.executeUpdate();
         } catch (SQLException e) {
            System.err.println("Database error: " + e.getMessage());
            throw new RuntimeException();
         }
      }

      @Override
      public void getStats(inference.UUID uuid, StreamObserver<StatsResult> responseObserver) {
         try (Connection conn = DriverManager.getConnection(DB_URL, "postgres", DB_PASSWORD)) {
            PreparedStatement statPs = conn.prepareStatement(statQuery);
            statPs.setObject(1, UUID.fromString(uuid.getUuid()));
            ResultSet rs = statPs.executeQuery();
            if (rs.next()) {
               // exists
               int promptTokens = rs.getInt("prompt_tokens");
               int completionTokens = rs.getInt("completion_tokens");
               int requests = rs.getInt("requests");
               int compactions = rs.getInt("compactions");
               int contextLength = rs.getInt("context_length");

               StatsSuccess success = StatsSuccess.newBuilder()
                     .setCompactions(compactions)
                     .setCompletionTokens(completionTokens)
                     .setContextLength(contextLength)
                     .setPromptTokens(promptTokens)
                     .setRequests(requests)
                     .build();

               StatsResult result = StatsResult.newBuilder().setSuccess(success).build();
               responseObserver.onNext(result);
            } else {
               // does not exist
               StatsResult result = StatsResult.newBuilder().setStatus(NOT_FOUND).build();
               responseObserver.onNext(result);
            }
            responseObserver.onCompleted();
         } catch (SQLException e) {
            System.err.println("Database error: " + e.getMessage());
            throw new RuntimeException(e);
         }
      }
   }

   static class AuthenticationImpl extends AuthenticationServiceGrpc.AuthenticationServiceImplBase {
      static String existenceQuery = "SELECT COUNT(*) FROM users WHERE username = ?";
      static String insertUserQuery = "INSERT INTO users (id, username, salt, hash) VALUES (?, ?, ?, ?)";
      static String insertStatQuery = "INSERT INTO statistics (id) VALUES (?)";
      static String getUserTuple = "SELECT * FROM users WHERE username = ?";

      @Override
      public void sign(Credentials credentials, StreamObserver<LoginResult> responseObserver) {
         String username = credentials.getUsername();
         String password = credentials.getPassword();
         try (Connection conn = DriverManager.getConnection(DB_URL, "postgres", DB_PASSWORD)) {
            PreparedStatement existencePs = conn.prepareStatement(existenceQuery);
            existencePs.setString(1, username);

            ResultSet rs = existencePs.executeQuery();
            rs.next(); // Sits before the row so make it go ahead by one

            if (rs.getInt(1) > 0) {
               // Already exists so send 409 conflict
               LoginResult result = LoginResult.newBuilder().setStatus(CONFLICT).build();
               responseObserver.onNext(result);
            } else {
               // New user
               PreparedStatement insertUserPs = conn.prepareStatement(insertUserQuery);
               String salt = Base64.getEncoder().encodeToString(generateSalt());
               UUID id = UUID.randomUUID();
               insertUserPs.setObject(1, id);
               insertUserPs.setString(2, username);
               insertUserPs.setString(3, salt);
               insertUserPs.setString(4, sha256(password.concat(salt)));
               insertUserPs.executeUpdate();
               LoginSuccess success = LoginSuccess.newBuilder()
                     .setUuid(inference.UUID.newBuilder().setUuid(id.toString()).build()).build();
               LoginResult result = LoginResult.newBuilder().setSuccess(success).build();
               PreparedStatement statPs = conn.prepareStatement(insertStatQuery);
               statPs.setObject(1, id);
               statPs.executeUpdate();
               responseObserver.onNext(result);
            }

            responseObserver.onCompleted();

         } catch (SQLException e) {
            System.err.println("Database error: " + e.getMessage());
            throw new RuntimeException(e);
         }
      }

      @Override
      public void login(Credentials credentials, StreamObserver<LoginResult> responseObserver) {
         String username = credentials.getUsername();
         String password = credentials.getPassword();

         try (Connection conn = DriverManager.getConnection(DB_URL, "postgres", DB_PASSWORD)) {
            PreparedStatement getUserTuplePs = conn.prepareStatement(getUserTuple);
            getUserTuplePs.setString(1, username);
            ResultSet rs = getUserTuplePs.executeQuery();
            if (rs.next()) {
               UUID id = rs.getObject("id", UUID.class);
               String salt = rs.getString("salt");
               String hash = rs.getString("hash");

               String currentHash = sha256(password.concat(salt));

               if (hash.equals(currentHash)) {
                  LoginSuccess success = LoginSuccess.newBuilder()
                        .setUuid(inference.UUID.newBuilder().setUuid(id.toString()).build()).build();
                  LoginResult result = LoginResult.newBuilder().setSuccess(success).build();
                  responseObserver.onNext(result);
                  responseObserver.onCompleted();
               } else {
                  LoginResult result = LoginResult.newBuilder().setStatus(UNAUTHORISED).build();
                  responseObserver.onNext(result);
                  responseObserver.onCompleted();
               }
            } else {
               LoginResult result = LoginResult.newBuilder().setStatus(NOT_FOUND).build();
               responseObserver.onNext(result);
               responseObserver.onCompleted();
            }
         } catch (SQLException e) {
            System.err.println("Database error: " + e.getMessage());
         }
      }
   }

   public void start() throws IOException, Exception, UnknownHostException {
      int port = 8081;
      Dotenv dotenv = Dotenv.load();

      DB_PASSWORD = dotenv.get("DB_PASSWORD");
      DB_URL = dotenv.get("DB_URL");
      ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
      server = Grpc.newServerBuilderForPort(port, InsecureServerCredentials.create())
            .executor(executor)
            .addService(new AuthenticationImpl())
            .addService(new StatImpl())
            .build()
            .start();

      try (Connection initConn = DriverManager.getConnection(DB_URL, "postgres", DB_PASSWORD)) {
         initialise(initConn);
      }
      logger.info("Server started, listening on " + port);
      Runtime.getRuntime().addShutdownHook(new Thread() {
         @Override
         public void run() {
            // Use stderr here since the logger may have been reset by its JVM shutdown
            // hook.
            System.err.println("*** shutting down gRPC server since JVM is shutting down");
            try {
               InferenceDatabase.this.stop();
            } catch (InterruptedException e) {
               if (server != null) {
                  server.shutdownNow();
               }
               e.printStackTrace(System.err);
            } finally {
               executor.shutdown();
            }
            System.err.println("*** server shut down");
         }
      });
   }

   private void stop() throws InterruptedException {
      if (server != null) {
         server.shutdown().awaitTermination(30, TimeUnit.SECONDS);
      }
   }

   /**
    * Await termination on the main thread since the grpc library uses daemon
    * threads.
    */
   private void blockUntilShutdown() throws InterruptedException {
      if (server != null) {
         server.awaitTermination();
      }
   }

   /**
    * Main launches the server from the command line.
    */
   public static void main(String[] args) throws Exception, InterruptedException {
      final InferenceDatabase server = new InferenceDatabase();
      server.start();
      server.blockUntilShutdown();
   }
}
