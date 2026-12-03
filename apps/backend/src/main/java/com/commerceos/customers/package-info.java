@org.springframework.modulith.ApplicationModule(
        id = "customers",
        displayName = "Customers",
        allowedDependencies = {"identity :: application", "tenancy :: application", "shared :: *"})
package com.commerceos.customers;
