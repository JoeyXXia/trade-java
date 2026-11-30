package dev.commerceflow.trade.catalog;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import static dev.commerceflow.trade.catalog.CatalogTypes.*;

@Service @Profile("database")
public class CatalogReads {
    private final CatalogService service;
    private final ObjectProvider<CatalogCache> cache;
    public CatalogReads(CatalogService service,ObjectProvider<CatalogCache> cache){this.service=service;this.cache=cache;}
    public Product detail(long id){
        if(id<=0)throw new Missing();
        var enabled=cache.getIfAvailable();
        return enabled==null?service.detail(id):enabled.read(id,()->service.detail(id));
    }
}
