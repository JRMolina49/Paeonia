/**
 * Supplies care information and listings for a species.
 *
 * @author Conrad
 */
public interface PlantCatalog
{
    /**
     * Looks up a species in the catalog.
     * @param speciesId non-blank species identifier
     * @return a non-null result; unknown species have empty care and listings
     * @throws IllegalArgumentException if the identifier is null or blank
     */
    CatalogResult lookup(String speciesId);

    /**
     * Looks up a species, optionally using its common name as an alternate search term.
     * @param speciesId non-blank species identifier
     * @param commonName common name that may help locate a matching catalog entry
     * @return the catalog result for the species
     */
    default CatalogResult lookup(String speciesId, String commonName)
    {
        return lookup(speciesId);
    }
}
