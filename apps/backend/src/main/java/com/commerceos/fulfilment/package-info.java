@org.springframework.modulith.ApplicationModule(
        id = "fulfilment",
        displayName = "Fulfilment",
        allowedDependencies = {"tenancy", "catalog", "inventory", "orders", "shared :: *"})
package com.commerceos.fulfilment;
