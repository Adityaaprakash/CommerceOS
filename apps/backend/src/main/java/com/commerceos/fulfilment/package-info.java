@org.springframework.modulith.ApplicationModule(
        id = "fulfilment",
        displayName = "Fulfilment",
        allowedDependencies = {
            "tenancy :: application",
            "catalog :: application",
            "inventory :: application",
            "inventory :: domain",
            "orders :: application",
            "orders :: domain",
            "shared :: *"
        })
package com.commerceos.fulfilment;
