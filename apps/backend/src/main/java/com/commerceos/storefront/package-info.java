@org.springframework.modulith.ApplicationModule(
        id = "storefront",
        displayName = "Storefront",
        allowedDependencies = {"catalog", "tenancy", "shared :: *"})
package com.commerceos.storefront;
