import static org.junit.Assert.*;
import org.junit.Test;

/** Checks that the demo offers usable, clearly labeled sample data. */
public class DemoPlantCatalogTest
{
    @Test
    public void includesCareAndSampleListingForEachDemoSpecies()
    {
        LocalPlantCatalog catalog = DemoPlantCatalog.create();
        String[] speciesNames = {
            "Aloe vera", "Monstera deliciosa", "Paeonia lactiflora"
        };
        String[] listingNames = {
            "Aloe plant (not for sale)",
            "Monstera plant (not for sale)",
            "Peony plant (not for sale)"
        };
        for (int i = 0; i < speciesNames.length; i++)
        {
            CatalogResult result = catalog.lookup(speciesNames[i]);
            assertFalse(result.getCareText().isBlank());
            assertEquals(1, result.getListings().size());
            assertEquals(speciesNames[i], result.getListings().get(0).getSpeciesId());
            assertEquals(listingNames[i], result.getListings().get(0).getDisplayName());
        }
        assertTrue(catalog.lookup("unknown").getListings().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> catalog.lookup(null));
    }
}
