@org.springframework.modulith.ApplicationModule(
        id = "customers",
        displayName = "Customers",
        allowedDependencies = {"identity", "tenancy", "shared :: *"})
package com.commerceos.customers;
