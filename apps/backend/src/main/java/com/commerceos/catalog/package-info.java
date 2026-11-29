@org.springframework.modulith.ApplicationModule(
        id = "catalog",
        displayName = "Catalog",
        allowedDependencies = {"tenancy", "shared :: *"})
package com.commerceos.catalog;
