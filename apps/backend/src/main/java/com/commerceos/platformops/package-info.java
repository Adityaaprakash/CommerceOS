@org.springframework.modulith.ApplicationModule(
        id = "platformops",
        displayName = "Platform Operations",
        allowedDependencies = {
            "identity :: application",
            "tenancy :: *",
            "catalog",
            "catalog :: application",
            "catalog :: domain",
            "inventory",
            "inventory :: application",
            "inventory :: domain",
            "customers",
            "customers :: application",
            "orders",
            "orders :: application",
            "orders :: domain",
            "payments",
            "payments :: application",
            "payments :: domain",
            "fulfilment",
            "fulfilment :: application",
            "checkout",
            "storefront",
            "shared :: *"
        })
package com.commerceos.platformops;
