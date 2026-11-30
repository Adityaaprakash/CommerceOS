@org.springframework.modulith.ApplicationModule(
        id = "platformops",
        displayName = "Platform Operations",
        allowedDependencies = {
            "identity",
            "tenancy :: *",
            "catalog",
            "inventory",
            "customers",
            "orders",
            "payments",
            "fulfilment",
            "checkout",
            "storefront",
            "shared :: *"
        })
package com.commerceos.platformops;
