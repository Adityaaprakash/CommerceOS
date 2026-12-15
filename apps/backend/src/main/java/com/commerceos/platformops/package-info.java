@org.springframework.modulith.ApplicationModule(
        id = "platformops",
        displayName = "Platform Operations",
        allowedDependencies = {
            "identity :: application",
            "tenancy :: *",
            "catalog",
            "inventory",
            "customers",
            "orders",
            "orders :: application",
            "orders :: domain",
            "payments",
            "payments :: application",
            "payments :: domain",
            "fulfilment",
            "checkout",
            "storefront",
            "shared :: *"
        })
package com.commerceos.platformops;
