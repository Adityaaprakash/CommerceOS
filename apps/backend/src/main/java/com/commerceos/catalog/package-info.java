@org.springframework.modulith.ApplicationModule(
        id = "catalog",
        displayName = "Catalog",
        allowedDependencies = {"tenancy :: application", "shared :: *"})
package com.commerceos.catalog;
