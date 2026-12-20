@org.springframework.modulith.ApplicationModule(
        id = "storefront",
        displayName = "Storefront",
        allowedDependencies = {
            "catalog :: application",
            "inventory :: application",
            "tenancy :: application",
            "shared :: *"
        })
package com.commerceos.storefront;
