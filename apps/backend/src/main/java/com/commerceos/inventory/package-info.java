@org.springframework.modulith.ApplicationModule(
        id = "inventory",
        displayName = "Inventory",
        allowedDependencies = {"catalog :: application", "catalog :: domain", "tenancy :: application", "shared :: *"})
package com.commerceos.inventory;
