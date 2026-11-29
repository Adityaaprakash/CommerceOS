@org.springframework.modulith.ApplicationModule(
        id = "inventory",
        displayName = "Inventory",
        allowedDependencies = {"catalog", "tenancy", "shared :: *"})
package com.commerceos.inventory;
