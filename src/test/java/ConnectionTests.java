import com.scalekit.Environment;
import com.scalekit.ScalekitClient;
import com.scalekit.exceptions.APIException;
import com.scalekit.grpc.scalekit.v1.connections.*;
import com.scalekit.grpc.scalekit.v1.organizations.CreateOrganization;
import com.scalekit.grpc.scalekit.v1.organizations.Organization;
import io.grpc.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class ConnectionTests {

    //configs
    private static String domain;
    private static String testOrg;
    private static String testConnection;

    private static ScalekitClient client;



    @BeforeAll
    static void init(){
        //Init client
        String environmentUrl = System.getenv("SCALEKIT_ENVIRONMENT_URL");
        String  clientId = System.getenv("SCALEKIT_CLIENT_ID");
        String apiSecret = System.getenv("SCALEKIT_CLIENT_SECRET");
        domain = System.getenv("TEST_DOMAIN");
        testOrg = System.getenv("TEST_ORGANIZATION");
        testConnection = System.getenv("TEST_CONNECTION");

        client = new ScalekitClient(environmentUrl, clientId, apiSecret);
    }

    // Organizations a test creates; deleted after each test so runs leave no data behind.
    private final List<String> createdOrgIds = new ArrayList<>();

    @AfterEach
    void deleteCreatedOrganizations() {
        List<String> failures = new ArrayList<>();
        for (String orgId : createdOrgIds) {
            try {
                client.organizations().deleteById(orgId);
            } catch (APIException e) {
                // Already gone is fine; any other failure leaves data behind, so report it.
                if (e.getGrpcStatusCode() != Status.Code.NOT_FOUND.value()) {
                    failures.add(orgId + ": " + e.getMessage());
                }
            }
        }
        createdOrgIds.clear();
        assertTrue(failures.isEmpty(), "Could not delete test organizations: " + failures);
    }

    @Test
    public void ConnectionTest(){

        ListConnectionsResponse response = client.connections().listConnectionsByDomain(domain);
        assertTrue(response.getConnectionsCount() > 0);

        response = client.connections().listConnectionsByOrganization(testOrg);
        assertTrue(response.getConnectionsCount() > 0);

        Connection connection = client.connections().getConnectionById(testConnection, testOrg);


        assertEquals(testConnection, connection.getId());
        assertEquals(ConnectionProvider.OKTA, connection.getProvider());
        String connectionURL  =Environment.defaultConfig().siteName + "/sso/v1/oidc/" + connection.getId() + "/test";
        assertEquals(connectionURL, connection.getTestConnectionUri());

    }

    @Test
    public void CreateConnectionTest(){

        Organization organization = client.organizations().create(
                CreateOrganization.newBuilder()
                        .setDisplayName("Test Organization For Connection Creation")
                        .build()
        );

        assert organization != null;
        createdOrgIds.add(organization.getId());

        Connection connection = client.connections().createConnection(organization.getId(), CreateConnection.newBuilder()
                        .setProvider(ConnectionProvider.OKTA)
                        .setType(ConnectionType.OIDC)
                .build());

        assert connection != null;


        assertEquals(ConnectionProvider.OKTA, connection.getProvider());
        String connectionURL  =Environment.defaultConfig().siteName + "/sso/v1/oidc/" + connection.getId() + "/test";
        assertEquals(connectionURL, connection.getTestConnectionUri());

    }

  @Test
    public void DeleteConnectionTest(){

        Organization organization = client.organizations().create(
                CreateOrganization.newBuilder()
                        .setDisplayName("Test Organization For Connection Deletion")
                        .build()
        );

        assert organization != null;
        createdOrgIds.add(organization.getId());

        Connection connection = client.connections().createConnection(organization.getId(), CreateConnection.newBuilder()
                        .setProvider(ConnectionProvider.OKTA)
                        .setType(ConnectionType.OIDC)
                .build());

        assert connection != null;

        client.connections().deleteConnection(connection.getId(), organization.getId());

      assertThrows(APIException.class, () -> client.connections().getConnectionById(connection.getId(),organization.getId()));


    }
}
