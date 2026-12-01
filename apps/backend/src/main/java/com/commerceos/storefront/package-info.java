@org.springframework.modulith.ApplicationModule(
        id = "storefront",
        displayName = "Storefront",
        allowedDependencies = {"catalog :: application", "tenancy :: application", "shared :: *"})
package com.commerceos.storefront;
