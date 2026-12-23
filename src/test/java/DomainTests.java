import com.scalekit.ScalekitClient;
import com.scalekit.grpc.grpc.gateway.protoc_gen_openapiv2.options.Operation;
import com.scalekit.grpc.scalekit.v1.domains.Domain;
import com.scalekit.grpc.scalekit.v1.domains.DomainType;
import com.scalekit.grpc.scalekit.v1.domains.CreateDomainRequest;
import com.scalekit.grpc.scalekit.v1.domains.CreateDomain;
import com.scalekit.grpc.scalekit.v1.organizations.Organization;
import com.scalekit.grpc.scalekit.v1.organizations.CreateOrganization;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

public class DomainTests {

    private static ScalekitClient client;

    // Deleting this organization after the class also deletes every domain the tests add.
    private static Organization testOrganization;

    @BeforeAll
    static void init(){
        //Init client
        String environmentUrl = System.getenv("SCALEKIT_ENVIRONMENT_URL");
        String  clientId = System.getenv("SCALEKIT_CLIENT_ID");
        String apiSecret = System.getenv("SCALEKIT_CLIENT_SECRET");

        client = new ScalekitClient(environmentUrl, clientId, apiSecret);
        testOrganization = client.organizations().create(CreateOrganization.newBuilder()
                .setDisplayName("Test Organization For Domains")
                .build());
    }

    @AfterAll
    static void cleanup() {
        if (testOrganization != null) {
            client.organizations().deleteById(testOrganization.getId());
        }
    }

    @Test
    public void DomainTest(){
        Organization organization  = testOrganization;
        assert organization != null;
        String domainName = UUID.randomUUID().toString().substring(0,10) + ".test";
        
        CreateDomainRequest request = CreateDomainRequest.newBuilder()
                .setOrganizationId(organization.getId())
                .setDomain(CreateDomain.newBuilder()
                        .setDomain(domainName)
                        .build())
                .build();
        
        Domain domain = client.domains().createDomain(request);
        Assertions.assertEquals(domainName, domain.getDomain());

        List<Domain> retrievedDomain = client.domains().listDomainsByOrganizationId(organization.getId());
        Assertions.assertFalse(retrievedDomain.isEmpty());

        Domain retrievedDomainById = client.domains().getDomainById(organization.getId(), domain.getId());
        Assertions.assertEquals(domain.getId(), retrievedDomainById.getId());
    }

    @Test
    public void testCreateDomainWithHomeRealmDiscoveryType() {
        Organization organization = testOrganization;
        assert organization != null;
        String domainName = UUID.randomUUID().toString().substring(0, 10) + ".test";
        
        CreateDomainRequest request = CreateDomainRequest.newBuilder()
                .setOrganizationId(organization.getId())
                .setDomain(CreateDomain.newBuilder()
                        .setDomain(domainName)
                        .setDomainType(DomainType.ORGANIZATION_DOMAIN)
                        .build())
                .build();
        
        Domain domain = client.domains().createDomain(request);
        Assertions.assertEquals(domainName, domain.getDomain());
        Assertions.assertEquals(DomainType.ORGANIZATION_DOMAIN, domain.getDomainType());
    }

    @Test
    public void testCreateDomainWithJitProvisioningDomainType() {
        Organization organization = testOrganization;
        assert organization != null;
        String domainName = UUID.randomUUID().toString().substring(0, 10) + ".test";
        
        CreateDomainRequest request = CreateDomainRequest.newBuilder()
                .setOrganizationId(organization.getId())
                .setDomain(CreateDomain.newBuilder()
                        .setDomain(domainName)
                        .setDomainType(DomainType.ALLOWED_EMAIL_DOMAIN)
                        .build())
                .build();
        
        Domain domain = client.domains().createDomain(request);
        Assertions.assertEquals(domainName, domain.getDomain());
        Assertions.assertEquals(DomainType.ALLOWED_EMAIL_DOMAIN, domain.getDomainType());
    }

    @Test
    public void testCreateDomainWithoutDomainType() {
        Organization organization = testOrganization;
        assert organization != null;
        String domainName = UUID.randomUUID().toString().substring(0, 10) + ".test";
        
        CreateDomainRequest request = CreateDomainRequest.newBuilder()
                .setOrganizationId(organization.getId())
                .setDomain(CreateDomain.newBuilder()
                        .setDomain(domainName)
                        .build())
                .build();
        
        Domain domain = client.domains().createDomain(request);
        Assertions.assertEquals(domainName, domain.getDomain());
        // When domainType is not specified, it should default to DOMAIN_TYPE_UNSPECIFIED
        Assertions.assertEquals(DomainType.ORGANIZATION_DOMAIN, domain.getDomainType());
    }

    @Test
    public void testDeleteDomain() {
        Organization organization = testOrganization;
        assert organization != null;
        // Use a more unique domain name to avoid conflicts
        String domainName = UUID.randomUUID().toString().substring(0, 10) + ".test";
        
        // Create a domain first
        try {
            CreateDomainRequest request = CreateDomainRequest.newBuilder()
                    .setOrganizationId(organization.getId())
                    .setDomain(CreateDomain.newBuilder()
                            .setDomain(domainName)
                            .build())
                    .build();
            Domain domain = client.domains().createDomain(request);
            Assertions.assertEquals(domainName, domain.getDomain());
            Assertions.assertNotNull(domain.getId());
            
            // Verify the domain exists
            Domain retrievedDomain = client.domains().getDomainById(organization.getId(), domain.getId());
            Assertions.assertEquals(domain.getId(), retrievedDomain.getId());
            
            // Delete the domain
            client.domains().deleteDomain(organization.getId(), domain.getId());
            
            // Verify the domain is deleted by trying to get it (should throw an exception)
            try {
                client.domains().getDomainById(organization.getId(), domain.getId());
                Assertions.fail("Domain should have been deleted");
            } catch (Exception e) {
                // Expected behavior - domain should not exist after deletion
                Assertions.assertTrue(e.getMessage().contains("not found") || e.getMessage().contains("NOT_FOUND"));
            }
        } catch (com.scalekit.exceptions.APIException e) {
            // Print the full error message for debugging
            System.err.println("APIException creating domain: " + e.getMessage());
            System.err.println("Error code: " + e.getScalekitErrorCode());
            throw e;
        }
    }

    @Test
    public void testListDomainsByOrganizationId() {
        Organization organization  = testOrganization;
        assert organization != null;
        String domainName = UUID.randomUUID().toString().substring(0, 10) + ".test";
        CreateDomainRequest request = CreateDomainRequest.newBuilder()
                .setOrganizationId(organization.getId())
                .setDomain(CreateDomain.newBuilder()
                        .setDomain(domainName)
                        .build())
                .build();
        Domain domain = client.domains().createDomain(request);
        Assertions.assertEquals(domainName, domain.getDomain());
        List<Domain> domains = client.domains().listDomainsByOrganizationId(organization.getId());
        Assertions.assertFalse(domains.isEmpty());
    }

    @Test
    public void testListDomainsByHomeRealmDiscoveryType() {
        Organization organization  = testOrganization;
        assert organization != null;
        String domainName = UUID.randomUUID().toString().substring(0, 10) + ".test";
        CreateDomainRequest request = CreateDomainRequest.newBuilder()
                .setOrganizationId(organization.getId())
                .setDomain(CreateDomain.newBuilder()
                        .setDomain(domainName)
                        .setDomainType(DomainType.ORGANIZATION_DOMAIN)
                        .build())
                .build();
        Domain domain = client.domains().createDomain(request);
        Assertions.assertEquals(domainName, domain.getDomain());
        Assertions.assertEquals(DomainType.ORGANIZATION_DOMAIN, domain.getDomainType());
        Assertions.assertNotNull(domain.getId(), "Domain ID should not be null");

        // Filter by domain type - the created domain should appear in this filtered list
        List<Domain> domains = client.domains().listDomainsByOrganizationId(organization.getId(), DomainType.ORGANIZATION_DOMAIN);
        Assertions.assertFalse(domains.isEmpty(), "Filtered list should not be empty");

        Assertions.assertTrue(domains.stream().anyMatch(d -> d.getDomain().equals(domainName)),
                "Created domain '" + domainName + "' should appear in the filtered list");
    }

    @Test
    public void testListDomainsByJitProvisioningDomainType() {
        Organization organization = testOrganization;
        assert organization != null;
        String domainName = UUID.randomUUID().toString().substring(0, 10) + ".test";
        CreateDomainRequest request = CreateDomainRequest.newBuilder()
                .setOrganizationId(organization.getId())
                .setDomain(CreateDomain.newBuilder()
                        .setDomain(domainName)
                        .setDomainType(DomainType.ALLOWED_EMAIL_DOMAIN)
                        .build())
                .build();
        Domain domain = client.domains().createDomain(request);
        Assertions.assertEquals(domainName, domain.getDomain());
        Assertions.assertEquals(DomainType.ALLOWED_EMAIL_DOMAIN, domain.getDomainType());
        Assertions.assertNotNull(domain.getId(), "Domain ID should not be null");
        
        // Filter by domain type - the created domain should appear in this filtered list
        List<Domain> domains = client.domains().listDomainsByOrganizationId(organization.getId(), DomainType.ALLOWED_EMAIL_DOMAIN);
        Assertions.assertFalse(domains.isEmpty(), "Filtered list should not be empty");
        
        Assertions.assertTrue(domains.stream().anyMatch(d -> d.getDomain().equals(domainName)),
            "Created domain '" + domainName + "' should appear in the filtered list");
    }
}
